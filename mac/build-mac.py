"""Builds dist/Hop.app for Apple silicon and Intel, on any system with Go. Usage: build-mac.py icon-1024.png [rcodesign mac.pem]

With the last two it signs the app with Hop's own certificate, so macOS sees every version as the same app and keeps the
permissions it was given. It is not an Apple certificate. rcodesign is https://github.com/indygreg/apple-platform-rs"""
import hashlib, io, os, plistlib, shutil, struct, subprocess, sys, tempfile
from PIL import Image
app='dist/Hop.app/Contents'; shutil.rmtree('dist',ignore_errors=True)
os.makedirs(app+'/MacOS'); os.makedirs(app+'/Resources')
bins=[]
for arch,cpu,sub in (('amd64',0x01000007,3),('arm64',0x0100000C,0)):
    out=f'dist/{arch}'
    subprocess.run(['go','build','-trimpath','-ldflags=-s -w','-o',out,'.'],check=True,env={**os.environ,'GOOS':'darwin','GOARCH':arch,'CGO_ENABLED':'0'})
    bins.append((cpu,sub,open(out,'rb').read())); os.remove(out)
off=1<<14; head=struct.pack('>II',0xCAFEBABE,2); body=b''
for cpu,sub,b in bins:
    pos=off+len(body); head+=struct.pack('>IIIII',cpu,sub,pos,len(b),14)
    body+=b+b'\0'*(-len(b)%(1<<14))
end=off+sum(len(b)+(-len(b)%(1<<14)) for _,_,b in bins[:-1])+len(bins[-1][2])
data=(head.ljust(off,b'\0')+body)[:end]
open(app+'/MacOS/Hop','wb').write(data); os.chmod(app+'/MacOS/Hop',0o755)
src=Image.open(sys.argv[1]).convert('RGBA'); icns=b''
for t,s in ((b'icp4',16),(b'icp5',32),(b'ic07',128),(b'ic08',256),(b'ic09',512),(b'ic10',1024),(b'ic11',32),(b'ic12',64),(b'ic13',256),(b'ic14',512)):
    f=io.BytesIO(); src.resize((s,s),Image.LANCZOS).save(f,'PNG'); icns+=t+struct.pack('>I',len(f.getvalue())+8)+f.getvalue()
open(app+'/Resources/Hop.icns','wb').write(b'icns'+struct.pack('>I',len(icns)+8)+icns)
plistlib.dump({'CFBundleName':'Hop','CFBundleDisplayName':'Hop','CFBundleIdentifier':'app.hop.transfer','CFBundleExecutable':'Hop','CFBundleIconFile':'Hop',
 'CFBundlePackageType':'APPL','CFBundleShortVersionString':'2.4','CFBundleVersion':'28','LSMinimumSystemVersion':'13.0','NSPrincipalClass':'NSApplication','LSApplicationCategoryType':'public.app-category.utilities',
 'NSAppTransportSecurity':{'NSAllowsLocalNetworking':True,'NSAllowsArbitraryLoadsInWebContent':True},'NSHighResolutionCapable':True,
 'NSDownloadsFolderUsageDescription':'Hop saves files from your phone in Downloads.',
 # Files and folders can be dropped on the Dock icon, but Hop never offers to open them.
 'CFBundleDocumentTypes':[{'CFBundleTypeName':'Files and folders','CFBundleTypeRole':'Viewer','LSHandlerRank':'None','LSItemContentTypes':['public.data','public.folder']}],
 # macOS lets an app see and join a Wi-Fi by name only with this permission.
 'NSLocationUsageDescription':'macOS needs this before Hop can join your phone’s Wi-Fi link. Hop never looks at where you are.',
 'NSLocationWhenInUseUsageDescription':'macOS needs this before Hop can join your phone’s Wi-Fi link. Hop never looks at where you are.',
 'NSBonjourServices':['_hop._tcp'],
 'NSBluetoothAlwaysUsageDescription':'Hop finds your phone over Bluetooth, and can send files that way when there is no Wi-Fi.',
 'NSLocalNetworkUsageDescription':'Hop exchanges files with your phone over your own network.'},open(app+'/Info.plist','wb'))
if len(sys.argv)>3:
    tool,pem=sys.argv[2:4]
    der=subprocess.run(['openssl','x509','-in',pem,'-outform','DER'],check=True,capture_output=True).stdout
    # The rule by which macOS knows later versions: identifier "app.hop.transfer" and certificate leaf = H"..."
    name=b'app.hop.transfer'; num=lambda *n:struct.pack('>%dI'%len(n),*n)
    rule=num(1,6,2,len(name))+name+b'\0'*(-len(name)%4)+num(4,0,20)+hashlib.sha1(der).digest()
    rule=num(0xfade0c00,len(rule)+8)+rule
    with tempfile.NamedTemporaryFile() as f:
        f.write(rule); f.flush()
        subprocess.run([tool,'sign','--pem-file',pem,'--timestamp-url','none','--code-requirements-file',f.name,'dist/Hop.app'],check=True)
