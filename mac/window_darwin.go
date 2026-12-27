package main

import (
	"fmt"
	"log"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"unsafe"

	"github.com/ebitengine/purego"
	"github.com/ebitengine/purego/objc"
)

// Hop's window: a normal Mac window with a Dock icon and menus that shows the page the background copy serves.
// It talks to AppKit through purego, so it builds on any system without Apple's tools.

type rect struct{ X, Y, W, H float64 }

type window struct {
	app, win, web, delegate objc.ID
	picking                 bool // the open panel is showing
	cfg                     *Config
	ensure                  func() (*Config, error) // starts the background copy if it is not running
	busy, quitting          bool
	awake                   objc.ID // held while files move, so the Mac neither sleeps nor slows Hop down
	starting                atomic.Bool
	dueMu                   sync.Mutex
	due                     []func()
	looks                   int    // how often it looked for the phone’s network
	sight                   string // what there was when it looked at everything
}

var ui window

func init() {
	runtime.LockOSThread() // AppKit only works on the first thread
}

func sel(s string) objc.SEL { return objc.RegisterName(s) }

func class(s string) objc.ID { return objc.ID(objc.GetClass(s)) }

func str(s string) objc.ID {
	return class("NSString").Send(sel("stringWithUTF8String:"), s)
}

func goStr(s objc.ID) string {
	if s == 0 {
		return ""
	}
	return objc.Send[string](s, sel("UTF8String"))
}

func runWindow(cfg *Config, ensure func() (*Config, error)) error {
	for _, f := range []string{"AppKit", "WebKit"} {
		if _, err := purego.Dlopen("/System/Library/Frameworks/"+f+".framework/"+f, purego.RTLD_NOW|purego.RTLD_GLOBAL); err != nil {
			return err
		}
	}
	ui.cfg, ui.ensure = cfg, ensure
	pool := class("NSAutoreleasePool").Send(sel("new"))
	cls, err := objc.RegisterClass("HopDelegate", objc.GetClass("NSObject"), nil, nil, []objc.MethodDef{
		{Cmd: sel("applicationShouldHandleReopen:hasVisibleWindows:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID, _ bool) bool {
			ui.show()
			ui.revive()
			return false
		}},
		{Cmd: sel("applicationShouldTerminate:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) uintptr {
			if ui.busy && !ui.quitting && !confirm("Files are still moving", "If you quit now, the transfer stops. To keep it going, close the window instead.", "Quit Hop", "Keep going") {
				return 0
			}
			return 1
		}},
		{Cmd: sel("applicationWillTerminate:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) {
			stopRunning(ui.cfg)
		}},
		// The red button only hides the window, so transfers go on and the Dock icon brings it back.
		{Cmd: sel("windowShouldClose:"), Fn: func(_ objc.ID, _ objc.SEL, w objc.ID) bool {
			if objc.Send[uint64](w, sel("styleMask"))&(1<<14) != 0 { // full screen
				w.Send(sel("toggleFullScreen:"), objc.ID(0))
				return false
			}
			w.Send(sel("orderOut:"), objc.ID(0))
			return false
		}},
		{Cmd: sel("hopShow:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.show() }},
		{Cmd: sel("hopFiles:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.pick() }},
		{Cmd: sel("hopText:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("text") }},
		{Cmd: sel("hopAuto:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("auto") }},
		{Cmd: sel("hopWifi:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("wifi") }},
		{Cmd: sel("hopDirect:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("direct") }},
		{Cmd: sel("hopBluetooth:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("blue") }},
		{Cmd: sel("hopConnect:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("connect") }},
		{Cmd: sel("hopGuest:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("guest") }},
		{Cmd: sel("hopSettings:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("settings") }},
		{Cmd: sel("hopClear:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("clear") }},
		{Cmd: sel("hopFolder:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("folder") }},
		// Files dropped on the Dock icon.
		{Cmd: sel("application:openURLs:"), Fn: func(_ objc.ID, _ objc.SEL, _, urls objc.ID) {
			ui.show()
			ui.offer(filePaths(urls))
		}},
		{Cmd: sel("toolbar:itemForItemIdentifier:willBeInsertedIntoToolbar:"), Fn: func(_ objc.ID, _ objc.SEL, _, id objc.ID, _ bool) objc.ID {
			return toolItem(goStr(id))
		}},
		{Cmd: sel("toolbarDefaultItemIdentifiers:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) objc.ID { return toolNames() }},
		{Cmd: sel("toolbarAllowedItemIdentifiers:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) objc.ID { return toolNames() }},
		{Cmd: sel("hopAskPlace:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.askPlace() }},
		{Cmd: sel("hopExchange:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.page("bluetooth") }},
		{Cmd: sel("hopRun:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.runDue() }},
		{Cmd: sel("hopRevived:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.load() }},
		{Cmd: sel("userContentController:didReceiveScriptMessage:"), Fn: func(_ objc.ID, _ objc.SEL, _, m objc.ID) {
			ui.heard(goStr(m.Send(sel("body")).Send(sel("description"))))
		}},
		{Cmd: sel("webView:runOpenPanelWithParameters:initiatedByFrame:completionHandler:"), Fn: func(_ objc.ID, _ objc.SEL, _, p, _, done objc.ID) {
			o := class("NSOpenPanel").Send(sel("openPanel"))
			dirs := objc.Send[bool](p, sel("allowsDirectories"))
			o.Send(sel("setAllowsMultipleSelection:"), objc.Send[bool](p, sel("allowsMultipleSelection")))
			o.Send(sel("setCanChooseDirectories:"), dirs)
			o.Send(sel("setCanChooseFiles:"), !dirs)
			o.Send(sel("setPrompt:"), str("Send"))
			var urls objc.ID
			if objc.Send[int64](o, sel("runModal")) == 1 {
				urls = o.Send(sel("URLs"))
			}
			// A block keeps the address of its code 16 bytes in.
			block := *(*unsafe.Pointer)(unsafe.Pointer(&done))
			purego.SyscallN(*(*uintptr)(unsafe.Add(block, 16)), uintptr(done), uintptr(urls))
		}},
		{Cmd: sel("webViewWebContentProcessDidTerminate:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { ui.load() }},
	})
	if err != nil {
		return err
	}
	ui.delegate = objc.ID(cls).Send(sel("new"))
	ui.app = class("NSApplication").Send(sel("sharedApplication"))
	ui.app.Send(sel("setActivationPolicy:"), 0)
	ui.app.Send(sel("setDelegate:"), ui.delegate)
	ui.menus()

	conf := class("WKWebViewConfiguration").Send(sel("new"))
	conf.Send(sel("userContentController")).Send(sel("addScriptMessageHandler:name:"), ui.delegate, str("hop"))
	size := rect{0, 0, 920, 640}
	const titled, closable, miniaturizable, resizable, fullSizeContent = 1, 2, 4, 8, 1 << 15
	ui.win = class("NSWindow").Send(sel("alloc")).Send(sel("initWithContentRect:styleMask:backing:defer:"), size, uint64(titled|closable|miniaturizable|resizable|fullSizeContent), uint64(2), false)
	// The window is one sheet of the system's own glass. The page on top of it leaves its background clear.
	glass := class("NSVisualEffectView").Send(sel("alloc")).Send(sel("initWithFrame:"), size)
	glass.Send(sel("setMaterial:"), 21) // under window background
	glass.Send(sel("setBlendingMode:"), 0)
	glass.Send(sel("setState:"), 0) // follows the window
	ui.web = class("WKWebView").Send(sel("alloc")).Send(sel("initWithFrame:configuration:"), size, conf)
	ui.web.Send(sel("setUIDelegate:"), ui.delegate)
	ui.web.Send(sel("setNavigationDelegate:"), ui.delegate)
	ui.web.Send(sel("setValue:forKey:"), class("NSNumber").Send(sel("numberWithBool:"), false), str("drawsBackground"))
	ui.web.Send(sel("setAutoresizingMask:"), uint64(2|16))
	glass.Send(sel("addSubview:"), ui.web)
	ui.win.Send(sel("setTitle:"), str("Hop"))
	ui.win.Send(sel("setReleasedWhenClosed:"), false)
	ui.win.Send(sel("setTitlebarAppearsTransparent:"), true)
	ui.win.Send(sel("setTitleVisibility:"), 1)
	ui.win.Send(sel("setTitlebarSeparatorStyle:"), 1) // none
	bar := class("NSToolbar").Send(sel("alloc")).Send(sel("initWithIdentifier:"), str("Hop"))
	bar.Send(sel("setDelegate:"), ui.delegate)
	bar.Send(sel("setDisplayMode:"), uint64(2)) // icons only
	bar.Send(sel("setAllowsUserCustomization:"), false)
	ui.win.Send(sel("setToolbarStyle:"), 3) // unified with the title bar
	ui.win.Send(sel("setToolbar:"), bar)
	ui.win.Send(sel("setTabbingMode:"), 2)
	ui.win.Send(sel("setDelegate:"), ui.delegate)
	ui.win.Send(sel("setContentView:"), glass)
	ui.win.Send(sel("setContentMinSize:"), struct{ W, H float64 }{700, 500})
	ui.win.Send(sel("center"))
	ui.win.Send(sel("setFrameAutosaveName:"), str("Hop"))
	ui.load()
	ui.show()
	loadWifi()
	loadBlue()
	pool.Send(sel("drain"))
	ui.app.Send(sel("run"))
	return nil
}

// main has something done on the first thread, soon.
func (u *window) main(f func()) {
	u.dueMu.Lock()
	u.due = append(u.due, f)
	u.dueMu.Unlock()
	u.delegate.Send(sel("performSelectorOnMainThread:withObject:waitUntilDone:"), sel("hopRun:"), objc.ID(0), false)
}

func (u *window) runDue() {
	u.dueMu.Lock()
	all := u.due
	u.due = nil
	u.dueMu.Unlock()
	for _, f := range all {
		f()
	}
}

func (u *window) load() {
	url := class("NSURL").Send(sel("URLWithString:"), str(fmt.Sprintf("http://127.0.0.1:%d/open?k=%s", u.cfg.Port, u.cfg.Admin)))
	u.web.Send(sel("loadRequest:"), class("NSURLRequest").Send(sel("requestWithURL:"), url))
}

func (u *window) show() {
	u.win.Send(sel("makeKeyAndOrderFront:"), objc.ID(0))
	u.win.Send(sel("makeFirstResponder:"), u.web) // the page only looks for the phone while it has the focus
	u.app.Send(sel("activateIgnoringOtherApps:"), true)
}

// page shows the window and lets the page do what a menu or toolbar button asks for.
func (u *window) page(what string) {
	u.show()
	u.web.Send(sel("evaluateJavaScript:completionHandler:"), str("window.hop&&hop('"+what+"')"), objc.ID(0))
}

// pick asks for files and folders in a sheet on the window, then offers them to the phone straight from the disk.
func (u *window) pick() {
	u.show()
	if u.picking || u.win.Send(sel("attachedSheet")) != 0 {
		return
	}
	u.picking = true
	o := class("NSOpenPanel").Send(sel("openPanel")).Send(sel("retain"))
	for _, y := range []string{"setAllowsMultipleSelection:", "setCanChooseDirectories:", "setCanChooseFiles:"} {
		o.Send(sel(y), true)
	}
	o.Send(sel("setPrompt:"), str("Send"))
	o.Send(sel("setMessage:"), str("Choose files or folders for your phone"))
	var done objc.Block
	done = objc.NewBlock(func(_ objc.Block, answer int) {
		if answer == 1 {
			u.offer(filePaths(o.Send(sel("URLs"))))
		}
		u.picking = false
		o.Send(sel("release"))
	})
	o.Send(sel("beginSheetModalForWindow:completionHandler:"), u.win, done)
	done.Release() // the panel keeps its own copy
}

func filePaths(urls objc.ID) []string {
	var out []string
	for i := range objc.Send[uint64](urls, sel("count")) {
		if u := urls.Send(sel("objectAtIndex:"), i); objc.Send[bool](u, sel("isFileURL")) {
			out = append(out, goStr(u.Send(sel("path"))))
		}
	}
	return out
}

func (u *window) offer(paths []string) {
	if len(paths) == 0 {
		return
	}
	u.web.Send(sel("evaluateJavaScript:completionHandler:"), str(fmt.Sprintf("window.hop&&hop('fly',%d)", len(paths))), objc.ID(0))
	c := u.cfg
	go func() {
		if err := sendPaths(c, paths); err != nil {
			log.Print("send: ", err)
		}
	}()
}

// The toolbar. Everything in it is in the menus too.
type tool struct{ name, title, symbol, action string }

var tools = []tool{
	{"files", "Send Files", "plus", "hopFiles:"},
	{"text", "Send Text", "text.bubble", "hopText:"},
	{"guest", "Guest Code", "qrcode", "hopGuest:"},
	{"settings", "Settings", "gearshape", "hopSettings:"},
}

func toolNames() objc.ID {
	a := class("NSMutableArray").Send(sel("array"))
	add := func(s string) { a.Send(sel("addObject:"), str(s)) }
	add("NSToolbarFlexibleSpaceItem")
	for _, t := range tools {
		if t.name == "settings" {
			add("NSToolbarSpaceItem") // macOS puts what follows in a piece of glass of its own
		}
		add(t.name)
	}
	return a
}

func toolItem(name string) objc.ID {
	for _, t := range tools {
		if t.name != name {
			continue
		}
		i := class("NSToolbarItem").Send(sel("alloc")).Send(sel("initWithItemIdentifier:"), str(name)).Send(sel("autorelease"))
		i.Send(sel("setLabel:"), str(t.title))
		i.Send(sel("setToolTip:"), str(t.title))
		i.Send(sel("setImage:"), class("NSImage").Send(sel("imageWithSystemSymbolName:accessibilityDescription:"), str(t.symbol), str(t.title)))
		i.Send(sel("setBordered:"), true)
		if t.name == "files" && objc.Send[bool](i, sel("respondsToSelector:"), sel("setStyle:")) {
			i.Send(sel("setStyle:"), 1) // the main thing to do is in colour, from macOS 26 on
		}
		i.Send(sel("setTarget:"), ui.delegate)
		i.Send(sel("setAction:"), sel(t.action))
		return i
	}
	return 0
}

// revive starts the background copy again if it has stopped, then loads the page afresh.
func (u *window) revive() {
	if !u.starting.CompareAndSwap(false, true) {
		return
	}
	old := *u.cfg
	go func() {
		defer u.starting.Store(false)
		if runningVersion(old.Port) == version {
			return
		}
		c, err := u.ensure()
		if err != nil {
			log.Print(err)
			return
		}
		u.cfg = c
		u.delegate.Send(sel("performSelectorOnMainThread:withObject:waitUntilDone:"), sel("hopRevived:"), objc.ID(0), true)
	}()
}

// heard handles the few things the page tells its window.
func (u *window) heard(m string) {
	what, arg, _ := strings.Cut(m, ":")
	switch what {
	case "busy": // the percentage on the Dock icon, or nothing
		u.app.Send(sel("dockTile")).Send(sel("setBadgeLabel:"), str(arg))
		u.busy = arg != ""
		info := class("NSProcessInfo").Send(sel("processInfo"))
		if u.busy && u.awake == 0 {
			u.awake = info.Send(sel("beginActivityWithOptions:reason:"), uint64(0x00FFFFFF), str("Files are moving")).Send(sel("retain"))
		} else if !u.busy && u.awake != 0 {
			info.Send(sel("endActivity:"), u.awake)
			u.awake.Send(sel("release"))
			u.awake = 0
		}
	case "files":
		u.pick()
	case "drag": // the empty top of the page, where a title bar would be
		if e := u.app.Send(sel("currentEvent")); e != 0 {
			if t := objc.Send[uint64](e, sel("type")); t == 1 || t == 6 { // the mouse button is down
				u.win.Send(sel("performWindowDragWithEvent:"), e)
			}
		}
	case "zoom":
		u.win.Send(sel("performZoom:"), objc.ID(0))
	case "ding": // something has landed
		if s := class("NSSound").Send(sel("soundNamed:"), str("Glass")); s != 0 {
			s.Send(sel("setVolume:"), float32(0.35))
			s.Send(sel("play"))
		}
	case "front": // a phone is asking to connect
		u.show()
	case "quit":
		u.quitting = true
		u.app.Send(sel("terminate:"), objc.ID(0))
	}
}

func confirm(title, text, yes, no string) bool {
	a := class("NSAlert").Send(sel("new"))
	a.Send(sel("setMessageText:"), str(title))
	a.Send(sel("setInformativeText:"), str(text))
	a.Send(sel("addButtonWithTitle:"), str(no))
	a.Send(sel("addButtonWithTitle:"), str(yes))
	return objc.Send[int64](a, sel("runModal")) == 1001
}

func (u *window) menus() {
	bar := class("NSMenu").Send(sel("new"))
	type item struct {
		title, action, key string
		mods               uint64
	}
	const cmd, shift, option = 1 << 20, 1 << 17, 1 << 19
	add := func(name string, items ...item) objc.ID {
		m := class("NSMenu").Send(sel("alloc")).Send(sel("initWithTitle:"), str(name))
		for _, i := range items {
			if i.title == "" {
				m.Send(sel("addItem:"), class("NSMenuItem").Send(sel("separatorItem")))
				continue
			}
			x := m.Send(sel("addItemWithTitle:action:keyEquivalent:"), str(i.title), sel(i.action), str(i.key))
			if i.mods != 0 {
				x.Send(sel("setKeyEquivalentModifierMask:"), i.mods)
			}
		}
		top := class("NSMenuItem").Send(sel("new"))
		top.Send(sel("setSubmenu:"), m)
		bar.Send(sel("addItem:"), top)
		return m
	}
	add("Hop", item{"About Hop", "orderFrontStandardAboutPanel:", "", 0}, item{},
		item{"Settings…", "hopSettings:", ",", 0}, item{},
		item{"Hide Hop", "hide:", "h", 0}, item{"Hide Others", "hideOtherApplications:", "h", cmd | option}, item{"Show All", "unhideAllApplications:", "", 0}, item{},
		item{"Quit Hop", "terminate:", "q", 0})
	add("File", item{"Send Files…", "hopFiles:", "o", 0}, item{"Send Text…", "hopText:", "t", 0}, item{"Send with Bluetooth File Exchange…", "hopExchange:", "", 0}, item{},
		item{"Let Someone Send to You…", "hopGuest:", "g", 0}, item{},
		item{"Show Received Files", "hopFolder:", "l", cmd | option}, item{"Clear Recents", "hopClear:", "", 0}, item{},
		item{"Close Window", "performClose:", "w", 0})
	add("Edit", item{"Undo", "undo:", "z", 0}, item{"Redo", "redo:", "z", cmd | shift}, item{},
		item{"Cut", "cut:", "x", 0}, item{"Copy", "copy:", "c", 0}, item{"Paste", "paste:", "v", 0}, item{"Select All", "selectAll:", "a", 0})
	add("Phone", item{"Connect a Phone…", "hopConnect:", "", 0}, item{},
		item{"Pick the Fastest Way", "hopAuto:", "1", 0}, item{"Use Wi-Fi", "hopWifi:", "2", 0}, item{"Use Direct", "hopDirect:", "3", 0}, item{"Use Bluetooth", "hopBluetooth:", "4", 0})
	add("View", item{"Enter Full Screen", "toggleFullScreen:", "f", cmd | 1<<18})
	w := add("Window", item{"Minimize", "performMiniaturize:", "m", 0}, item{"Zoom", "performZoom:", "", 0}, item{},
		item{"Hop", "hopShow:", "0", 0})
	// This one must reach the window even when it is hidden.
	w.Send(sel("itemWithTitle:"), str("Hop")).Send(sel("setTarget:"), u.delegate)
	u.app.Send(sel("setMainMenu:"), bar)
	u.app.Send(sel("setWindowsMenu:"), w)
}
