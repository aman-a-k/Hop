package main

import (
	"bufio"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
)

// A tunnel carries the phone's connections to Hop through one Bluetooth channel, so that everything above it works as
// it does over Wi-Fi: the encryption, the progress, the history, and going on after a break.
//
// Both sides send frames: a byte for the kind, two for the connection it belongs to, two for the length, then that many
// bytes. Each side may only have so much of a connection on its way at a time. That keeps a big file from
// getting in the way of everything else on a slow channel.

const (
	frameOpen = 1 + iota // the phone starts a connection
	frameData
	frameEnd  // this side has nothing more to say
	frameDrop // the connection is gone, both ways
	frameRoom // so many more bytes may come
)

const frameMost, tunnelRoom = 4 << 10, 32 << 10

type tunnel struct {
	line  io.ReadWriteCloser
	send  sync.Mutex
	mu    sync.Mutex
	pipes map[uint16]*pipe
}

// pipe is one connection inside the tunnel.
type pipe struct {
	t      *tunnel
	id     uint16
	mu     sync.Mutex
	turn   *sync.Cond
	queue  []byte // came from the phone, not passed on yet
	ended  bool   // nothing more will come
	room   int    // how much the phone still takes
	gone   bool
	halves int
	conn   net.Conn
}

// carry runs the Mac's end of a tunnel until the channel breaks. Each connection of the phone gets one from dial.
func carry(line io.ReadWriteCloser, dial func() (net.Conn, error)) error {
	t := &tunnel{line: line, pipes: map[uint16]*pipe{}}
	defer func() {
		line.Close()
		t.mu.Lock()
		all := t.pipes
		t.pipes = nil
		t.mu.Unlock()
		for _, p := range all {
			p.drop(false)
		}
	}()
	r := bufio.NewReaderSize(line, 16<<10)
	var h [5]byte
	for {
		if _, err := io.ReadFull(r, h[:]); err != nil {
			return err
		}
		id, n := binary.BigEndian.Uint16(h[1:]), int(binary.BigEndian.Uint16(h[3:]))
		if h[0] < frameOpen || h[0] > frameRoom || n > frameMost {
			return errors.New("that is not Hop")
		}
		b := make([]byte, n)
		if _, err := io.ReadFull(r, b); err != nil {
			return err
		}
		t.mu.Lock()
		p := t.pipes[id]
		if h[0] == frameOpen {
			p = &pipe{t: t, id: id, room: tunnelRoom}
			p.turn = sync.NewCond(&p.mu)
			t.pipes[id] = p
			go p.run(dial)
		}
		t.mu.Unlock()
		if p == nil {
			continue // it ended on this side a moment ago
		}
		switch h[0] {
		case frameData:
			p.mu.Lock()
			p.queue = append(p.queue, b...)
			full := len(p.queue) > tunnelRoom
			p.turn.Broadcast()
			p.mu.Unlock()
			if full {
				p.drop(true)
			}
		case frameEnd:
			p.mu.Lock()
			p.ended = true
			p.turn.Broadcast()
			p.mu.Unlock()
		case frameDrop:
			p.drop(false)
		case frameRoom:
			if n == 4 {
				p.mu.Lock()
				p.room += int(binary.BigEndian.Uint32(b))
				p.turn.Broadcast()
				p.mu.Unlock()
			}
		}
	}
}

func (t *tunnel) write(kind byte, id uint16, b []byte) error {
	f := make([]byte, 5, 5+len(b))
	f[0] = kind
	binary.BigEndian.PutUint16(f[1:], id)
	binary.BigEndian.PutUint16(f[3:], uint16(len(b)))
	t.send.Lock()
	defer t.send.Unlock()
	_, err := t.line.Write(append(f, b...))
	return err
}

func (p *pipe) run(dial func() (net.Conn, error)) {
	c, err := dial()
	if err != nil {
		p.drop(true)
		return
	}
	p.mu.Lock()
	gone := p.gone
	p.conn = c
	p.mu.Unlock()
	if gone {
		c.Close()
		return
	}
	go p.up(c)
	p.down(c)
}

// down passes on what the phone sent, and lets the phone send more once it is through.
func (p *pipe) down(c net.Conn) {
	passed := 0
	for {
		p.mu.Lock()
		for len(p.queue) == 0 && !p.ended && !p.gone {
			p.turn.Wait()
		}
		b := p.queue
		p.queue = nil
		gone := p.gone
		p.mu.Unlock()
		if gone {
			return
		}
		if len(b) == 0 {
			if t, ok := c.(interface{ CloseWrite() error }); ok {
				_ = t.CloseWrite()
			}
			p.half()
			return
		}
		if _, err := c.Write(b); err != nil {
			p.drop(true)
			return
		}
		if passed += len(b); passed >= tunnelRoom/4 {
			if p.t.write(frameRoom, p.id, binary.BigEndian.AppendUint32(nil, uint32(passed))) != nil {
				return
			}
			passed = 0
		}
	}
}

// up sends the phone what this Mac answers, as fast as the phone takes it.
func (p *pipe) up(c net.Conn) {
	b := make([]byte, frameMost)
	for {
		p.mu.Lock()
		for p.room == 0 && !p.gone {
			p.turn.Wait()
		}
		most, gone := min(p.room, len(b)), p.gone
		p.mu.Unlock()
		if gone {
			return
		}
		n, err := c.Read(b[:most])
		if n > 0 {
			p.mu.Lock()
			p.room -= n
			p.mu.Unlock()
			if p.t.write(frameData, p.id, b[:n]) != nil {
				return
			}
		}
		if err == io.EOF {
			_ = p.t.write(frameEnd, p.id, nil)
			p.half()
			return
		}
		if err != nil {
			p.drop(true)
			return
		}
	}
}

// half ends one direction. After both, the connection is over.
func (p *pipe) half() {
	p.mu.Lock()
	p.halves++
	over := p.halves == 2
	p.mu.Unlock()
	if over {
		p.drop(false)
	}
}

func (p *pipe) drop(tell bool) {
	p.mu.Lock()
	was, c := p.gone, p.conn
	p.gone = true
	p.turn.Broadcast()
	p.mu.Unlock()
	if was {
		return
	}
	if c != nil {
		c.Close()
	}
	p.t.mu.Lock()
	if p.t.pipes[p.id] == p {
		delete(p.t.pipes, p.id)
	}
	p.t.mu.Unlock()
	if tell {
		_ = p.t.write(frameDrop, p.id, nil)
	}
}
