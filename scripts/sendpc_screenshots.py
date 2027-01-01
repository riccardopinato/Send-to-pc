"""Send to PC: authentic offline partial UI, never active transfer or LAN evidence."""
import argparse, hashlib, json, os, re, struct, subprocess, time, unittest, zlib
import xml.etree.ElementTree as ET
from pathlib import Path
BASE="ec89edacc849222617eeacf4b009e2830d52e134"
BRANCH="refs/heads/ci/sendpc-screenshot-only-20270101-r2"
PATHS={".github/workflows/sendpc-screenshots.yml","scripts/sendpc_screenshots.py"}
PKG="com.riccardopinato.inviaalpc"
SHOTS=["01-istruzioni.png","02-connetti-offline.png","03-testo-link-offline.png","04-guida-rete.png"]
SIZE=(1080,1920)
def require(value,msg):
    if not value: raise RuntimeError(msg)
def run(*a,timeout=30,check=True):
    return subprocess.run(a,capture_output=True,timeout=timeout,check=check)
def git(*a): return run("git",*a).stdout.decode().strip()
def sha(b): return hashlib.sha256(b).hexdigest()
def norm(value): return " ".join(value.split()).casefold()
def scope():
    e=os.environ
    source=e.get("GITHUB_SHA","")
    require(e.get("GITHUB_REPOSITORY")=="riccardopinato/Send-to-pc"
            and e.get("GITHUB_EVENT_NAME")=="push" and e.get("GITHUB_REF")==BRANCH
            and re.fullmatch(r"[a-f0-9]{40}",source) and git("rev-parse","HEAD")==source,
            "exact branch/head/event required")
    require(git("rev-parse","HEAD^")==BASE and len(git("rev-list","--parents","-n","1","HEAD").split())==2,
            "exact one-parent main baseline required")
    require(set(git("diff","--name-only",BASE,source).splitlines())==PATHS,
            "additional paths forbidden")
    require(set(git("diff","--name-status",BASE,source).splitlines())=={"A\t"+p for p in PATHS},
            "only new screenshot-only files allowed")
    for path in sorted(PATHS):
        entry=git("ls-tree",source,"--",path)
        require(re.fullmatch(r"100644 blob [a-f0-9]{40}\t"+re.escape(path),entry),
                "only regular non-executable source files admitted")

def nodes(xml):
    parsed=ET.fromstring(xml)
    rows=[]
    for node in parsed.iter("node"):
        if node.get("package")!=PKG or node.get("visible-to-user")=="false":continue
        require("WebView" not in node.get("class",""),"unexpected app WebView, no ad/consent capture")
        coords=list(map(int,re.findall(r"-?\d+",node.get("bounds",""))))
        if len(coords)!=4:continue
        l,t,r,b=coords
        l,t,r,b=max(l,0),max(t,0),min(r,SIZE[0]),min(b,SIZE[1])
        if l>=r or t>=b:continue
        labels={norm(value) for key in ("text","content-desc") for value in node.get(key,"").splitlines() if value.strip()}
        rows.append((labels,((l+r)//2,(t+b)//2),node.get("clickable")=="true" and node.get("enabled")!="false"))
    return rows
def labels(n): return set().union(*(row[0] for row in n))
def seen(n,s,partial=False):return any(norm(s) in v for v in labels(n)) if partial else norm(s) in labels(n)
def point(n,s):
    pts={p for ls,p,active in n if active and norm(s) in ls}
    return next(iter(pts)) if len(pts)==1 else None
def safe(n):
    if not labels(n):return False
    forbidden=("connessione pronta","pc collegato e autenticato","trasferimento in corso",
               "indirizzo pc","codice connessione","access pin","pin di accesso","copia indirizzo",
               "termina sessione","pubblicità","annunci di test","startup diagnostics","test ad","ad choices",
               "impostazioni privacy","consent manager","file selezionati")
    for s in labels(n):
        if any(f in s for f in forbidden):return False
        if re.search(r"\b(?:\d{1,3}\.){3}\d{1,3}\b|\b\d{6,}\b|\b[\w.+-]+@[\w.-]+\.[a-z]{2,}\b",s):return False
        if re.search(r"https?://",s.replace("https://...","")):return False
    return True
def onboarding(n):
    return safe(n) and all(seen(n,s) for s in ("Stessa rete","Crea la sessione","Apri dal PC","Inizia"))
def offline(n):return safe(n) and seen(n,"Rete locale non disponibile")
def home(n):
    return offline(n) and all(seen(n,s) for s in ("Connetti i tuoi dispositivi","Contenuti dal telefono (opzionali)","File","Foto","Altri contenuti (testo o link)"))
def extras(n):
    return offline(n) and all(seen(n,s) for s in ("Nascondi altri contenuti","Testo","Scrivi o incolla del testo...","Link","https://..."))
def settings(n):
    return offline(n) and all(seen(n,s) for s in ("Impostazioni","Guida rete locale")) and seen(n,"Collega il telefono alla Wi-Fi",True)
def validate_png(data):
    require(data.startswith(b"\x89PNG\r\n\x1a\n") and 45<=len(data)<=8*1024*1024,
            "PNG size/signature rejected")
    pos=8; bpp=None; ended=False; phase="header"; anc=set(); compressed=bytearray()
    allowed={b"sRGB": lambda b: len(b)==1 and b[0]<=3,
             b"gAMA": lambda b:b==struct.pack(">I",45455),
             b"cHRM": lambda b:b==struct.pack(">8I",31270,32900,64000,33000,30000,60000,15000,6000)}
    while pos<len(data):
        require(pos+12<=len(data),"truncated PNG chunk")
        length=struct.unpack_from(">I",data,pos)[0];end=pos+12+length
        require(end<=len(data),"truncated PNG payload")
        name=data[pos+4:pos+8];payload=data[pos+8:end-4]
        require(zlib.crc32(name+payload)&0xffffffff==struct.unpack_from(">I",data,end-4)[0],"PNG CRC")
        if name==b"IHDR":
            require(phase=="header" and length==13,"invalid PNG header ordering")
            w,h,depth,typ,comp,filt,interlace=struct.unpack(">IIBBBBB",payload)
            require((w,h)==SIZE and depth==8 and typ in (2,6) and comp==filt==interlace==0,"unexpected PNG encoding")
            bpp=3 if typ==2 else 4;phase="ancillary"
        elif name in allowed:
            require(phase=="ancillary" and name not in anc and allowed[name](payload),
                    "unapproved or malformed PNG color metadata")
            anc.add(name)
        elif name==b"IDAT":
            require(phase in ("ancillary","data") and bpp is not None,"invalid PNG IDAT order")
            compressed.extend(payload);phase="data"
        elif name==b"IEND":
            require(phase=="data" and length==0 and end==len(data),"PNG IEND or trailing bytes")
            ended=True;phase="end"
        else:
            raise RuntimeError("unapproved PNG chunk; possible private metadata")
        pos=end
    require(ended and bpp and compressed,"PNG payload missing")
    stride=SIZE[0]*bpp+1;expected=stride*SIZE[1];codec=zlib.decompressobj()
    decoded=codec.decompress(compressed,expected+1)
    require(codec.eof and not codec.unused_data and not codec.unconsumed_tail
        and len(decoded)==expected and all(decoded[i]<=4 for i in range(0,expected,stride)),
        "invalid PNG scanlines")

def offline_flags(v):
    # Evaluate every predicate independently. None means command failure.
    # No raw settings/network addresses/serials go into diagnostic output.
    defaults=re.findall(r"(?im)^\s*Active default network:\s*(.*?)\s*$",v.get("connectivity") or "")
    qemu=v.get("kernel_qemu")=="1" or v.get("boot_qemu")=="1"
    return {
        "airplane":v.get("airplane")=="1",
        "wifi_setting":v.get("wifi_setting")=="0",
        "wifi_service":bool(re.search(r"(?im)^\s*Wifi is disabled\s*$",v.get("wifi_service") or "")),
        "mobile_data":v.get("mobile_data")=="0",
        "no_default_network":len(defaults)==1 and defaults[0].casefold() in ("none","null"),
        "qemu":qemu,"api35":v.get("sdk")=="35","x86_64":v.get("abi")=="x86_64",
        "same_serial":bool(v.get("same_serial")), "adb_device":v.get("adb_state")=="device",
        "all_queries_success":all(v.get(k) is not None for k in
            ("airplane","wifi_setting","wifi_service","mobile_data","connectivity","kernel_qemu","boot_qemu","sdk","abi","same_serial","adb_state"))
    }


def offline_categories(v):
    # Report only finite categories, never a serial, device fingerprint,
    # network name/handle/address or arbitrary shell output.
    def setting(key):
        x=v.get(key)
        return "missing" if x is None else x if x in ("0","1","2","3","null") else "other"
    defaults=re.findall(r"(?im)^\s*Active default network:\s*(.*?)\s*$",v.get("connectivity") or "")
    return {
      "airplane_setting":setting("airplane"),"wifi_setting":setting("wifi_setting"),
      "mobile_data_setting":setting("mobile_data"),
      "wifi_service_status":"missing" if v.get("wifi_service") is None else
        "disabled" if re.search(r"(?im)^\s*Wifi is disabled\s*$",v["wifi_service"]) else
        "enabled" if re.search(r"(?im)^\s*Wifi is enabled\s*$",v["wifi_service"]) else "unrecognized",
      "default_network_status":"query_failed" if v.get("connectivity") is None else
        "line_missing" if len(defaults)==0 else "multiple_lines" if len(defaults)>1 else
        "none" if defaults[0].casefold() in ("none","null") else "present_or_unknown"
    }


def capture():
    def stage(name):print('SENDPC_STAGE',name,flush=True)
    stage('scope');scope()
    serial=run("adb","get-serialno").stdout.decode().strip()
    require(re.fullmatch(r"emulator-\d+",serial),"not emulator")
    def adb(*a,timeout=30,check=True):return run("adb","-s",serial,*a,timeout=timeout,check=check)
    def shell(*a,timeout=30):return adb("shell",*a,timeout=timeout).stdout.decode(errors="replace").strip()
    def emulator_identity():
        return ((shell("getprop","ro.kernel.qemu")=="1" or shell("getprop","ro.boot.qemu")=="1")
                and shell("getprop","ro.build.version.sdk")=="35"
                and shell("getprop","ro.product.cpu.abi")=="x86_64"
                and run("adb","get-serialno").stdout.decode().strip()==serial)
    require(emulator_identity(),"unexpected SDK/ABI/emulator identity")
    require(f"package:{PKG}" not in shell("pm","list","packages",PKG).splitlines(),"installed app already exists")
    shell("cmd","connectivity","airplane-mode","enable");shell("svc","wifi","disable");shell("svc","data","disable")
    def observation():
        def read(*a):
            try:
                result=adb(*a,timeout=10,check=False)
                return result.stdout.decode(errors="replace").strip() if result.returncode==0 else None
            except subprocess.TimeoutExpired:return None
        try:
            s=run("adb","get-serialno",timeout=10,check=False)
            same_serial=s.stdout.decode().strip()==serial if s.returncode==0 else None
        except subprocess.TimeoutExpired:same_serial=None
        return {"airplane":read("shell","settings","get","global","airplane_mode_on"),
                "wifi_setting":read("shell","settings","get","global","wifi_on"),
                "mobile_data":read("shell","settings","get","global","mobile_data"),
                "wifi_service":read("shell","cmd","wifi","status"),
                "connectivity":read("shell","dumpsys","connectivity"),
                "kernel_qemu":read("shell","getprop","ro.kernel.qemu"),
                "boot_qemu":read("shell","getprop","ro.boot.qemu"),
                "sdk":read("shell","getprop","ro.build.version.sdk"),
                "abi":read("shell","getprop","ro.product.cpu.abi"),
                "same_serial":same_serial,"adb_state":read("get-state")}
    def snapshot():
        v=observation()
        return {"flags":offline_flags(v),"categories":offline_categories(v)}
    def healthy(s):return all(s["flags"].values())
    def diagnostic(stage,s):
        print("SENDPC_OFFLINE_DIAGNOSTIC",json.dumps({"stage":stage,**s},sort_keys=True),flush=True)
    def initial_offline():
        previous=None
        for attempt in range(20):
            first=snapshot()
            if first!=previous:
                diagnostic("initial-"+str(attempt+1),first);previous=first
            if healthy(first):
                time.sleep(1)
                second=snapshot()
                diagnostic("initial-stability-"+str(attempt+1),second)
                if healthy(second):return
            time.sleep(1)
        diagnostic("initial-failed",snapshot())
        raise RuntimeError("initial stable offline boundary not verified")
    def network_guard():
        # No reassertion or recovery after app installation. Any transition
        # terminates the capture, with no artifact uploaded.
        first=snapshot()
        if not healthy(first):diagnostic("guard-first-failed",first)
        require(healthy(first),"offline boundary lost")
        time.sleep(1)
        second=snapshot()
        if not healthy(second):diagnostic("guard-second-failed",second)
        require(healthy(second),"offline boundary not stable")
    stage("offline-preflight-before-build");initial_offline()
    # Do not pay for a build if the emulator cannot prove its network boundary.
    stage("compile-debug-on-host")
    result=run("./gradlew","assembleDebug","--stacktrace",timeout=1200,check=False)
    print("SENDPC_BUILD_EXIT",result.returncode,flush=True)
    require(result.returncode==0,"ephemeral debug build failed (no APK upload)")
    network_guard()
    apk=Path("app/build/outputs/apk/debug/app-debug.apk")
    require(apk.is_file(),"missing ephemeral debug APK")
    sdk=Path(os.environ["ANDROID_HOME"])
    aapt=sorted(sdk.glob("build-tools/*/aapt"),key=lambda x:tuple(map(int,re.findall(r"\d+",x.parent.name))))[-1]
    badging=run(str(aapt),"dump","badging",str(apk)).stdout.decode()
    require(re.search(r"(?m)^package: name='com.riccardopinato.inviaalpc' versionCode='49' versionName='1.28.5'",badging)
        and re.search(r"(?m)^application-debuggable$",badging),"unexpected debug identity")
    signer=run(str(aapt.with_name("apksigner")),"verify","--print-certs",str(apk)).stdout.decode()
    require("CN=Android Debug" in signer and signer.count("certificate SHA-256 digest:")==1,"not sole debug signer")

    shell("wm","size","1080x1920");shell("wm","density","360")
    shell("settings","put","system","font_scale","1.0")
    shell("settings","put","system","accelerometer_rotation","0")
    shell("settings","put","system","user_rotation","0")
    shell("cmd","uimode","night","no")
    def display_guard():
        require(bool(re.search(r"(?m)^Override size: 1080x1920\s*$",shell("wm","size")))
            and bool(re.search(r"(?m)^Override density: 360\s*$",shell("wm","density")))
            and float(shell("settings","get","system","font_scale"))==1.0
            and shell("settings","get","system","accelerometer_rotation")=="0"
            and shell("settings","get","system","user_rotation")=="0","wrong display")
    display_guard()
    shell("input","keyevent","KEYCODE_WAKEUP");shell("wm","dismiss-keyguard")

    stage('offline-fixture-before-install');network_guard();require(emulator_identity(),"emulator changed before install")
    adb("install",str(apk),timeout=180)
    stage('debug-installed');network_guard();require(emulator_identity(),"emulator changed after install")
    pkg=shell("dumpsys","package",PKG)
    require(set(re.findall(r"(?m)^\s*versionCode=(\d+)\b",pkg))=={"49"} and
            set(re.findall(r"(?m)^\s*versionName=(.+?)\s*$",pkg))=={"1.28.5"},"installed version mismatch")
    stage('before-main-launch');network_guard();display_guard()
    shell("am","start","-W","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER","-n",PKG+"/.MainActivity",timeout=90)
    stage('main-launched');network_guard();display_guard()
    pid=shell("pidof",PKG);require(pid.isdigit(),"unique process absent")
    def front():
        windows=shell("dumpsys","window","windows")
        matches=re.findall(r"(?m)^\s*mCurrentFocus=Window\{[^\n]*?\bu\d+\s+([^/\s}]+)/([^\s}]+)\}",windows)
        return shell("pidof",PKG)==pid and len(matches)==1 and matches[0] in ((PKG,".MainActivity"),(PKG,PKG+".MainActivity"))
    def fresh():
        if not front(): return None
        p=f"/data/local/tmp/sendpc-shot-{time.monotonic_ns()}.xml"
        try:
            r=adb("shell","uiautomator","dump",p,check=False,timeout=18)
            if r.returncode or not re.search(rb"dumped to:\s*"+re.escape(p.encode())+rb"(?=\s|$)",r.stdout+r.stderr):return None
            xml=adb("exec-out","cat",p,check=False)
            if xml.returncode or not xml.stdout or not front():return None
            return nodes(xml.stdout)
        except (ET.ParseError,subprocess.TimeoutExpired):return None
        finally: adb("shell","rm","-f",p,check=False)
    def wait(stage,predicate):
        until=time.monotonic()+80; samples=0
        while time.monotonic()<until:
            n=fresh()
            if n:
                samples+=1
                if predicate(n):return n
            time.sleep(1)
        print("SENDPC_UI_DIAGNOSTIC",json.dumps({"stage":stage,"fresh_samples":samples,"front":front()}),flush=True)
        raise RuntimeError("required UI state absent: "+stage)

    def scroll(direction="down"):
        require(direction in ("up","down"),"invalid scroll")
        a,b=("1500","650") if direction=="down" else ("650","1500")
        shell("input","swipe","540",a,"540",b,"550");time.sleep(1)
    def seek(stage,predicate):
        for direction in (None,)+("up",)*3+("down",)*6:
            n=wait(stage,lambda n:bool(labels(n)))
            if predicate(n):return n
            if direction:scroll(direction)
        return wait(stage,predicate)
    def tap(name):
        n=seek("target",lambda n:point(n,name) is not None)
        x,y=point(n,name);shell("input","tap",str(x),str(y))
    shots={}
    def shot(name,stage,predicate):
        seek(stage,predicate)
        network_guard();display_guard();require(emulator_identity(),"emulator changed")
        before=wait(stage,predicate);network_guard()
        raw=adb("exec-out","screencap","-p").stdout;validate_png(raw)
        after=fresh();network_guard();display_guard();require(emulator_identity(),"emulator changed")
        require(after and predicate(after) and labels(before)==labels(after),"unstable capture")
        shots[name]=raw
    stage('onboarding-state');first=wait("initial onboarding",lambda n:seen(n,"Start") or seen(n,"Inizia"))
    if not seen(first,"Inizia"):
        # Choose Italian through the actual application's ordinary locale UI;
        # never simulate stored preferences or approve UMP/ads.
        tap("System · English")
        tap("Italiano")
        wait("Italian selection",lambda n:seen(n,"Inizia"))
    stage('capture-guide');shot(SHOTS[0],"Italian local instructions",onboarding)
    tap("Inizia")
    stage('capture-idle');shot(SHOTS[1],"idle connect offline",home)
    tap("Altri contenuti (testo o link)")
    stage('capture-optional');shot(SHOTS[2],"empty text and link offline",extras)
    tap("Impostazioni")
    stage('capture-local-network-guide');shot(SHOTS[3],"local network guide offline",settings)
    network_guard();display_guard();require(emulator_identity(),"emulator changed before artifact")
    require(set(shots)==set(SHOTS) and len({sha(b) for b in shots.values()})==4,"final evidence mismatch")
    out=Path("build/sendpc-screenshots");require(not out.exists(),"stale output");out.mkdir(parents=True)
    for name in SHOTS:(out/name).write_bytes(shots[name])
    require(set(p.name for p in out.iterdir())==set(SHOTS),"artifact allowlist")
    print("SENDPC_SCREENSHOT_EVIDENCE",json.dumps({"source":os.environ["GITHUB_SHA"],"run":os.environ["GITHUB_RUN_ID"],
          "scope":"offline partial real UI; no connection, session, address, PIN, transfer, ads or provider traffic claim",
          "screenshots":[{"file":n,"sha256":sha(shots[n]),"width":SIZE[0],"height":SIZE[1]} for n in SHOTS],
          "visual_review":"NOT_VERIFIED","lan_transfer":"NOT_RUN","store_ready":False}))
class Tests(unittest.TestCase):
    def ns(self,*labels):return [(set(map(norm,labels)),(1,2),True)]
    def test_onboarding(self):
        n=self.ns("Stessa rete","Crea la sessione","Apri dal PC","Inizia")
        self.assertTrue(onboarding(n));self.assertFalse(onboarding(n+self.ns("Codice connessione")))
    def test_idle(self):
        n=self.ns("Rete locale non disponibile","Connetti i tuoi dispositivi","Contenuti dal telefono (opzionali)","File","Foto","Altri contenuti (testo o link)")
        self.assertTrue(home(n))
        self.assertFalse(home(n+self.ns("192.168.1.1")))
        self.assertFalse(home(n+self.ns("Pubblicità")))
        self.assertFalse(home(n+self.ns("Connessione pronta")))
    def test_extra(self):
        n=self.ns("Rete locale non disponibile","Nascondi altri contenuti","Testo","Scrivi o incolla del testo...","Link","https://...")
        self.assertTrue(extras(n));self.assertTrue(safe(n))
        for bad in ("https://example.com","123456","someone@example.com","File selezionati"):
            self.assertFalse(extras(n+self.ns(bad)))
    def test_settings(self):
        n=self.ns("Rete locale non disponibile","Impostazioni","Guida rete locale","1. Collega il telefono alla Wi-Fi della stessa rete locale del PC.")
        self.assertTrue(settings(n));self.assertFalse(settings(n+self.ns("Pubblicità")))
    def test_node_privacy(self):
        def xml(klass,text):
            return (f'<hierarchy><node package="{PKG}" class="{klass}" bounds="[10,20][30,40]" text="{text}"/></hierarchy>').encode()
        with self.assertRaises(RuntimeError):nodes(xml("android.webkit.WebView","consent"))
        self.assertFalse(safe(nodes(xml("android.widget.TextView","192.168.1.1"))))
        self.assertFalse(safe(nodes(xml("android.widget.TextView","Codice connessione"))))
    def test_offline_diagnostics(self):
        healthy={"airplane":"1","wifi_setting":"0","mobile_data":"0","wifi_service":"Wifi is disabled\nDetails",
                 "connectivity":"Active default network: none\nOther",
                 "kernel_qemu":"1","boot_qemu":"","sdk":"35","abi":"x86_64","same_serial":True,"adb_state":"device"}
        self.assertTrue(all(offline_flags(healthy).values()))
        for key,value,flag in (("airplane","0","airplane"),("wifi_setting","3","wifi_setting"),
                              ("mobile_data","null","mobile_data"),("wifi_service","Wifi is enabled","wifi_service"),
                              ("connectivity","Active default network: 123","no_default_network"),
                              ("connectivity","some unrelated line","no_default_network"),
                              ("connectivity","Active default network: none\nActive default network: 123","no_default_network"),
                              ("sdk","34","api35"),("abi","arm64-v8a","x86_64"),("same_serial",False,"same_serial"),
                              ("adb_state","offline","adb_device")):
            v={**healthy,key:value};flags=offline_flags(v)
            self.assertFalse(flags[flag]);self.assertFalse(all(flags.values()))
        failed={**healthy,"mobile_data":None}
        self.assertFalse(offline_flags(failed)["all_queries_success"])
        self.assertEqual(offline_categories(failed)["mobile_data_setting"],"missing")
        private={**healthy,"connectivity":"Active default network: 192.168.1.1","wifi_service":"privateSSID"}
        self.assertEqual(offline_categories(private)["default_network_status"],"present_or_unknown")
        self.assertNotIn("192.168",json.dumps(offline_categories(private)))
        self.assertNotIn("privateSSID",json.dumps(offline_categories(private)))
        self.assertEqual(offline_categories({**healthy,"connectivity":"Active default network: null"})["default_network_status"],"none")
    def test_strict_png(self):
        def chunk(name,payload):
            return struct.pack(">I",len(payload))+name+payload+struct.pack(">I",zlib.crc32(name+payload)&0xffffffff)
        sig=b"\x89PNG\r\n\x1a\n"
        header=chunk(b"IHDR",struct.pack(">IIBBBBB",*SIZE,8,2,0,0,0))
        data=chunk(b"IDAT",zlib.compress(bytes((SIZE[0]*3+1)*SIZE[1])))
        end=chunk(b"IEND",b"")
        validate_png(sig+header+chunk(b"sRGB",b"\x00")+data+end)
        for meta in (chunk(b"tEXt",b"secret\x00private"),chunk(b"iTXt",b"private"),
                     chunk(b"eXIf",b"private"),chunk(b"iCCP",b"profile"),chunk(b"sRGB",b"\x04"),
                     chunk(b"sRGB",b"\x00")*2):
            with self.assertRaises(RuntimeError):validate_png(sig+header+meta+data+end)
        with self.assertRaises(RuntimeError):validate_png(sig+header+data+end+b"trailing")
if __name__=="__main__":
    p=argparse.ArgumentParser();g=p.add_mutually_exclusive_group(required=True)
    g.add_argument("--scope",action="store_true");g.add_argument("--capture",action="store_true");g.add_argument("--self-test",action="store_true")
    a=p.parse_args()
    if a.scope:scope()
    elif a.capture:capture()
    else:unittest.main(argv=[__file__])
