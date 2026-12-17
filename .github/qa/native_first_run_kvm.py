#!/usr/bin/env python3
"""Real offline Android acceptance of 729adf2. Does not start an emulator or contact GitHub."""
import argparse, hashlib, json, os, re, shlex, subprocess, sys, time
from pathlib import Path
from urllib.parse import quote, unquote
from zipfile import ZipFile
import xml.etree.ElementTree as ET

HEAD = "729adf2722e8268c0be398cf70a33b6d74371996"
TREE = "9d976927e4279c0a4020c2d1875a02c33b69839f"
APP, TEST, COUNTER = "dev.aah", "dev.aah.test", "dev.aah.sample.counter"
DOCS = {"com.android.documentsui", "com.google.android.documentsui"}
INSTALLER = {"com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.permissioncontroller", "com.google.android.permissioncontroller"}
SETTINGS = "com.android.settings"
W, P, S = "AAH-QA729-OriginalWorkspace", "AAH-QA729-OriginalProject", "AAH-QA729-IsolatedSampleWorkspace"
P_PATH = f"{W}/{P}"
J = "dev.aah.StudioFirstRunInsetsDeviceTest"
METHOD = "titleAndChooseActionAreInsideTheVisibleSystemSafeArea"
PROJECTS = ("工程", "Projects")
CHANGE_WP = ("更换工程", "更换工作区", "Change project", "Change workspace")
EXTERNAL_TREE = "content://com.android.externalstorage.documents/tree/"
INTRO = ("Offline counter sample", "离线计数器样例")
CHOOSE = ("Choose a local folder and build", "选择本地目录并构建")
READY = ("Both JUnit tests passed and the APK was verified", "两个 JUnit 测试已通过，APK 已核验")
FAIL = ("The sample did not finish building", "样例未构建完成", "Build stopped.", "已停止本次构建。",
        "The sample build was stopped", "样例构建已停止")
INSTALL = ("Install sample APK", "安装样例 APK")
OPEN = ("Open counter", "打开计数器")
CHILD = ("Reauthorize and open sample project", "重新授权并打开样例工程")
SYSTEM_FOLDER = ("Use this folder", "使用这个文件夹", "使用此文件夹")
SOURCE_MARKER = b"synthetic original project; unchanged by offline sample\n"
SOURCE_PATH = f"/sdcard/{P_PATH}/app/src/main/assets/aah-qa-marker.txt"
DIGEST = re.compile(r"^[0-9a-f]{64}$")
HEX_CHILD = re.compile(r"^AAH-Counter-[0-9a-f]{10}$")
VERSION_ID = re.compile(r"^[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}$")
PLATFORM_JAR = "d9eb9da824d9e247a352f570f01e1169e725b2954bca9e283a71786c59b59f9a"

def require(ok, msg):
    if not ok:
        raise RuntimeError(msg)

def hash_file(path):
    h=hashlib.sha256()
    with open(path, "rb") as i:
        for chunk in iter(lambda:i.read(1024*1024), b""):
            h.update(chunk)
    return h.hexdigest()

def sha(data):
    return hashlib.sha256(data).hexdigest()

def normal(x):
    return (x or "").replace("’", "'").strip().casefold()

def match(value, labels, prefix=False):
    return any(normal(value).startswith(normal(x)) if prefix else normal(value)==normal(x) for x in labels)

def call(argv, limit=50, check=True, binary=False):
    p = subprocess.run([str(x) for x in argv], capture_output=True, timeout=limit)
    if check and p.returncode != 0:
        msg = (p.stderr or p.stdout).decode(errors="replace").strip()[-900:]
        raise RuntimeError(f"{Path(str(argv[0])).name} rc={p.returncode}: {msg}")
    return p.stdout if binary else p.stdout.decode(errors="replace").replace("\r\n","\n").replace("\r","\n")

def platform_pin(apk):
    # Check only the signed descriptor and enclosing SDK asset metadata. Never inflate the SDK here.
    prefix="assets/compose-sdk/"
    sdk,revision,descriptor=(prefix+n for n in ("sdk.zip","sdk.sha256","counter-platform.txt"))
    with ZipFile(apk) as package:
        entries={n:[e for e in package.infolist() if e.filename==n] for n in (sdk,revision,descriptor)}
        require(all(len(records)==1 and not records[0].is_dir() for records in entries.values()),
                "signed product omitted or duplicated native Android platform metadata")
        head=entries[descriptor][0]
        ver=entries[revision][0]
        require(1<=head.file_size<=216 and 64<=ver.file_size<=65,"native platform descriptor size mismatch")
        fields=package.read(head).decode("ascii").removesuffix("\n").split(" ")
        version=package.read(ver).decode("ascii").removesuffix("\n")
        require(len(fields)==5 and DIGEST.fullmatch(version) and fields[0]==version and fields[4]==PLATFORM_JAR,
                "signed descriptor does not pin the expected SDK version and Android platform hash")
        require(all(re.fullmatch(r"[0-9]{1,9}",field) for field in fields[1:4]),"malformed platform ZIP range")
        offset,span,raw=map(int,fields[1:4])
        member_limit=64*1024*1024
        require(0<=offset and 0<span<=member_limit and 0<raw<=member_limit and
                offset+span<=min(160*1024*1024,entries[sdk][0].file_size),"invalid platform ZIP range")
    return fields[4]

def measured_bars(data):
    """Two observations in one UI-thread callback; never infer visibility from reserved space."""
    if not isinstance(data,bytes) or not 1<=len(data)<=192:
        return None
    parts=data.removesuffix(b"\n").split(b"|")
    if len(parts)!=4 or parts[0]!=b"AAH_BARS_V2" or parts[1] not in {b"HOST",b"OVERLAY",b"NONE"}:
        return None
    def read(frame):
        if not re.fullmatch(rb"[01],[01](?:,(?:0|[1-9][0-9]{0,4})){4}",frame):
            return None
        a,b,top,bottom,reserved_top,reserved_bottom=map(int,frame.split(b","))
        if max(top,bottom,reserved_top,reserved_bottom)>16384:
            return None
        return {"status_visible":bool(a),"navigation_visible":bool(b),
                "status_top_px":top,"navigation_bottom_px":bottom,
                "status_reserved_top_px":reserved_top,"navigation_reserved_bottom_px":reserved_bottom}
    host=read(parts[2])
    focus=read(parts[3])
    if host is None or (parts[1]==b"NONE" and parts[3]!=b"-") or (parts[1]!=b"NONE" and focus is None):
        return None
    return {"focus":parts[1].decode("ascii"),"host_metrics":host,"focused_window":focus}

def valid_insets_png(image):
    # The dedicated portrait AVD is configured 480x960. Validate bounded, real Android
    # Bitmap PNG bytes rather than accepting a signature immediately followed by IEND.
    import struct, zlib
    if not 57<=len(image)<=8*1024*1024 or not image.startswith(b"\x89PNG\r\n\x1a\n"):
        return False
    pos=8
    compressed=bytearray()
    channels=None
    while pos+12<=len(image):
        size,tag=struct.unpack_from(">I4s",image,pos)
        stop=pos+size+12
        if stop>len(image) or zlib.crc32(image[pos+4:stop-4])!=struct.unpack_from(">I",image,stop-4)[0]:
            return False
        payload=image[pos+8:stop-4]
        if tag==b"IHDR":
            if pos!=8 or size!=13:
                return False
            w,h,depth,mode,compression,filtering,interlace=struct.unpack(">IIBBBBB",payload)
            if (w,h,depth,compression,filtering,interlace)!=(480,960,8,0,0,0) or mode not in (2,6):
                return False
            channels=3 if mode==2 else 4
        elif not channels:
            return False
        elif tag==b"IDAT":
            compressed.extend(payload)
        elif tag==b"IEND":
            if size or stop!=len(image) or not compressed:
                return False
            stride=480*channels+1
            try:
                decoder=zlib.decompressobj()
                pixels=decoder.decompress(compressed,960*stride+1)
            except zlib.error:
                return False
            return (decoder.eof and not decoder.unused_data and len(pixels)==960*stride
                    and all(f<=4 for f in pixels[::stride]))
        pos=stop
    return False

def inset_result(raw, stderr=""):
    canonical=raw.replace("\r\n","\n").replace("\r","\n")
    markers=list(re.finditer(r"(?m)^INSTRUMENTATION_STATUS_CODE: (0|-?[1-9][0-9]{0,2})$",canonical))
    codes=[int(m[1]) for m in markers]
    final=[int(x) for x in re.findall(r"(?m)^INSTRUMENTATION_CODE: (0|-?[1-9][0-9]{0,2})$",canonical)]
    names=re.findall(r"(?m)^INSTRUMENTATION_STATUS: test=(.+)$",canonical)
    classes=re.findall(r"(?m)^INSTRUMENTATION_STATUS: class=(.+)$",canonical)
    def identified(part):
        return (re.findall(r"(?m)^INSTRUMENTATION_STATUS: test=(.+)$",part)==[METHOD] and
                re.findall(r"(?m)^INSTRUMENTATION_STATUS: class=(.+)$",part)==[J])
    started=bool(codes and codes[0]==1 and identified(canonical[:markers[0].start()]))
    end=canonical[markers[0].end():markers[1].start()] if len(markers)==2 else ""
    finished=started and codes in ([1,0],[1,-1],[1,-2],[1,-3],[1,-4]) and identified(end)
    exact=(finished and names==[METHOD,METHOD] and classes==[J,J] and
           len(re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE:",canonical))==2 and
           len(re.findall(r"(?m)^INSTRUMENTATION_CODE:",canonical))==1)
    stream=re.search(r"(?m)^INSTRUMENTATION_RESULT: stream=",canonical)
    terminal=re.search(r"(?m)^INSTRUMENTATION_CODE: -1$",canonical)
    ok=re.search(r"(?m)^OK \(1 test\)$",canonical)
    bad=re.search(r"INSTRUMENTATION_(?:FAILED|ABORTED)|FAILURES!!!|onError: commandError=|INSTRUMENTATION_(?:STATUS|RESULT): *(?:stack|Error|shortMsg|longMsg)=|"
                  r"(?m:^\s*FAILED(?:\s*$|[:!]))|AssumptionViolatedException|"
                  r"keyDispatchingTimedOut|Input dispatching timed out",canonical+"\n"+stderr,re.I)
    passed=(exact and codes==[1,0] and final==[-1] and not bad and
            stream and terminal and ok and markers[1].end()<stream.start()<ok.start()<terminal.start() and
            len(re.findall(r"(?m)^INSTRUMENTATION_RESULT: stream=",canonical))==1 and
            not re.search(r"(?m)^INSTRUMENTATION_(?:RESULT|STATUS):",canonical[stream.end():ok.start()]) and
            not re.search(r"(?m)^INSTRUMENTATION_STATUS:",canonical[markers[1].end():]) and
            not re.search(r"(?m)^INSTRUMENTATION_RESULT:",canonical[:markers[1].end()]) and
            re.findall(r"(?im)^[ \t]*OK \([0-9]+ tests?\)[ \t]*$",canonical)==["OK (1 test)"])
    passed=bool(passed)
    result={"class":J,"method":METHOD,"case_codes":codes,"final_codes":final,"artifact":"not_reached",
            "skipped":sum(1 for x in codes if x in {-3,-4}),"started":started,"finished":finished,
            "tests_run":int(finished and codes[-1] not in {-3,-4}),
            "passed_count":int(passed),"status":"PASS" if passed else "FAIL"}
    if exact and codes==[1,-2] and final==[-1]:
        stacks=re.findall(r"(?m)^INSTRUMENTATION_STATUS: stack=(.*)$",end)
        if len(stacks)==1:
            m=re.fullmatch(r"java\.lang\.AssertionError: AAH_INSETS_V1\|([A-Z_]+)\|([A-Z_]+)\|"
                           r"(-?[0-9]{1,5}(?:,-?[0-9]{1,5}){16})",stacks[0])
            if m and m[1] in "TOUCH LAUNCH WIDTH LABELS PROJECT_CLICK ENTRY_TAP TITLE_FIND ACTION_FIND WINDOW BARS TITLE_BOUNDS ACTION_BOUNDS OVERLAP CAPTURE CLOSE".split() and m[2] in "ASSERT TIMEOUT SECURITY IO STATE ARGUMENT OTHER".split():
                dims=list(map(int,m[3].split(",")))
                if all(abs(x)<=16384 for x in dims):
                    result["failure"]={"stage":m[1],"kind":m[2],"dimensions":dims}
    return result

PICK_SCOPES={"01-W":"W","02-P":"P","06-S":"S","12-explicit-child":"CHILD"}
PICK_STEPS=("await_picker","storage_root","find_child","enter_child","tree_action","tap_use",
            "await_consent","consent_image","tap_allow","await_return","verify_workspace","returned")
PICK_FAULTS=("not_observed","no_accessibility_frame","malformed_accessibility_frame","adb_timeout",
             "state_timeout","ambiguous_controls","other_error")
PICK_BUTTON=("Use this folder","使用这个文件夹","使用此文件夹")
ROOT_BUTTON=("Show roots","显示根目录")
APP_LABEL="AAH 编程助手"

def dialog_title(app,folder):
    return (f"Allow {app} to access files in {folder}?",f"要允许{app}访问 {folder} 中的文件吗？")

def dialog_body(app,folder):
    return (f"This will let {app} access current and future content stored in {folder}.",
            f"这么做可让{app}访问目前及以后存储在 {folder} 中的内容。")

class PickerBlocked(RuntimeError):
    """Fixed error names only; raw UI/adb material remains private."""
    def __init__(self,fault):
        assert fault in PICK_FAULTS
        super().__init__(fault)
        self.fault=fault

class View:
    def __init__(self, xml):
        self.raw = xml
        self.root = ET.fromstring(xml)
        self.rows = list(self.root.iter("node"))
        self.parents = {n: par for par in self.rows for n in par if n.tag=="node"}

    @staticmethod
    def labels(n):
        return tuple(x for x in (n.get("text"), n.get("content-desc")) if x)

    @staticmethod
    def rect(n):
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds") or "")
        return tuple(map(int,m.groups())) if m else (0,0,0,0)

    def matches(self, labels, packages=None, prefix=False):
        return [n for n in self.rows if (packages is None or n.get("package") in packages)
                and n.get("enabled")=="true" and self.rect(n)[2]>self.rect(n)[0]
                and self.rect(n)[3]>self.rect(n)[1] and any(match(t,labels,prefix) for t in self.labels(n))]

    def words(self, packages=None):
        return [t for n in self.rows if packages is None or n.get("package") in packages for t in self.labels(n)]

    def has(self, labels, packages=None, prefix=False):
        return bool(self.matches(labels,packages,prefix))

    def has_label(self, labels, packages=None):
        return any(match(w,labels) for w in self.words(packages))

    def contains(self, text, packages=None):
        return any(normal(text) in normal(w) for w in self.words(packages))

    def belongs(self, packages):
        return any(n.get("package") in packages for n in self.rows)

    def ancestors(self, n):
        while n is not None:
            yield n
            n=self.parents.get(n)

    @staticmethod
    def resource(n, resource):
        pkg=n.get("package")
        return pkg in DOCS and n.get("resource-id") in (f"{pkg}:id/{resource}",f"android:id/{resource}")

    @staticmethod
    def visible(n):
        a,b,c,d=View.rect(n)
        return c>a and d>b

    def unique(self, nodes):
        out={id(n):n for n in nodes}
        return next(iter(out.values())) if len(out)==1 else None

    def docnodes(self, *resources):
        return [n for n in self.rows if self.visible(n) and any(self.resource(n,k) for k in resources)]

    def picker_window(self):
        docs=self.belongs(DOCS)
        app=self.belongs({APP})
        return "mixed" if docs and app else "documents_ui" if docs else "aah" if app else "other"

    def current_directory(self):
        if self.picker_window()!="documents_ui" or self.drawer_open():
            return None
        # AOSP NavigationViewManager uses Toolbar.setTitle(current path's leaf).
        # A folder in any recycler row or an ancestor breadcrumb is not that title.
        toolbar=self.unique(self.docnodes("toolbar"))
        if toolbar is None:
            return None
        titles=[n for n in toolbar if n.get("package") in DOCS
                and n.get("class","").endswith("TextView") and n.get("text") and self.visible(n)]
        n=self.unique(titles)
        return n.get("text") if n is not None else None

    def drawer_open(self):
        return bool(self.docnodes("roots_list","container_roots") and
                    any(self.resource(n,"roots_list") or n.get("class","").endswith("RootItemView")
                        for n in self.rows if n.get("package") in DOCS and self.visible(n)))

    def primary_root(self, labels):
        if not self.drawer_open():
            return None
        rows=[]
        for n in self.docnodes("title"):
            if not match(n.get("text"),labels):
                continue
            ancestors=list(self.ancestors(n))
            container=next((i for i,a in enumerate(ancestors) if self.resource(a,"roots_list")),None)
            if container is None:
                continue
            row=next((a for a in ancestors[1:container] if
                      a.get("package") in DOCS and a.get("enabled")=="true" and self.visible(a) and
                      (a.get("clickable")=="true" or a.get("class","").endswith("RootItemView"))),None)
            if row is not None:
                rows.append(row)
        return self.unique(rows)

    def docs_row(self, text):
        rows=[]
        for n in self.docnodes("title"):
            if not match(n.get("text"),(text,)) or not any(
                    self.resource(a,"dir_list") for a in self.ancestors(n)):
                continue
            row=next((a for a in self.ancestors(n) if
                      (self.resource(a,"item_root") or self.resource(a,"dir_list_item"))
                      and a.get("enabled")=="true" and self.visible(a)),None)
            if row is not None:
                rows.append(row)
        return self.unique(rows)

    def folder_row(self,text):
        return self.docs_row(text)

    def tree_action(self):
        nodes=[n for n in self.docnodes("button1") if n.get("resource-id")=="android:id/button1"
               and match(n.get("text"),PICK_BUTTON)]
        if not nodes:
            return "absent",None
        n=self.unique(nodes)
        if n is None:
            return "ambiguous",None
        if n.get("enabled")!="true" or n.get("clickable")!="true":
            return "disabled",None
        return "ready",n

    def tree_consent(self,target):
        # Only the focused DocumentsUI dialog, not the same words elsewhere in its layout.
        buttons=[n for n in self.docnodes("button1") if n.get("resource-id")=="android:id/button1"
                 and match(n.get("text"),("Allow","允许"))]
        if self.picker_window()!="documents_ui" or not buttons:
            return "absent",None
        n=self.unique(buttons)
        if n is None:
            return "ambiguous",None
        panel=next((q for q in self.ancestors(n) if self.resource(q,"parentPanel")),None)
        if panel is None or not any(self.resource(q,"buttonPanel") for q in self.ancestors(n) if q is not panel):
            return "unrecognized_dialog",None
        children=[q for q in panel.iter("node") if q.get("package")==n.get("package") and self.visible(q)]
        titles=[q for q in children if self.resource(q,"alertTitle")]
        messages=[q for q in children if self.resource(q,"message")]
        title=self.unique(titles)
        message=self.unique(messages)
        if ((titles and title is None) or (messages and message is None)):
            return "ambiguous",None
        if not (
            (title is None or match(title.get("text"),dialog_title(APP_LABEL,target))) and
            (message is None or match(message.get("text"),dialog_body(APP_LABEL,target))) and
            (title is not None or message is not None)
        ):
            return "unexpected_identity",None
        if n.get("enabled")!="true" or n.get("clickable")!="true":
            return "disabled",None
        return "ready",n


    def create_dialog(self):
        if self.picker_window()!="documents_ui":
            return None
        fields=[n for n in self.docnodes("text1") if n.get("resource-id")=="android:id/text1"
                and n.get("class","").endswith("EditText") and n.get("enabled")=="true"]
        field=self.unique(fields)
        if field is None:
            return None
        panel=next((n for n in self.ancestors(field) if self.resource(n,"parentPanel")),None)
        if panel is None:
            return None
        nodes=[n for n in panel.iter("node") if n.get("package")==field.get("package") and self.visible(n)]
        title=self.unique(n for n in nodes if self.resource(n,"alertTitle"))
        button=self.unique(n for n in nodes if n.get("resource-id")=="android:id/button1"
                           and n.get("enabled")==n.get("clickable")=="true"
                           and match(n.get("text"),("OK","确定")))
        if title is None or not match(title.get("text"),("New folder","新建文件夹")):
            return None
        return field,button

class QA:
    def __init__(self,args):
        self.args=args
        self.public_out=Path(args.out).resolve()
        self.public_out.mkdir(parents=True,exist_ok=True)
        self.summary_path=self.public_out/"native-first-run.json"
        require(not self.summary_path.exists(),"refusing to overwrite first-run receipt")
        self.out=self.public_out/"native-first-run-private"
        self.out.mkdir(exist_ok=False)
        self.abd=Path(args.sdk)/"platform-tools"/"adb"
        self.a=[self.abd,"-s",args.serial]
        self.bt=Path(args.sdk)/"build-tools"/args.build_tools
        self.seq=0
        self.latest=None
        self.active=False
        self.phase="preflight"
        self.log=[]
        self.receipt={"commit":HEAD,"tree":TREE,"serial":args.serial,"avd":args.avd_name,"status":"RUNNING",
                      "instrumentation":"NOT_STARTED","built_in_junit":"NOT_REACHED","installer":"NOT_REACHED",
                      "real_counts":[],"force_stop":"NOT_REACHED"}

    def put(self,name,value):
        f=self.out/name
        if isinstance(value,bytes):
            f.write_bytes(value)
        elif isinstance(value,str):
            f.write_text(value,encoding="utf-8")
        else:
            f.write_text(json.dumps(value,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")

    def record(self,phase, **fields):
        self.phase=phase
        item=dict(phase=phase,utc=time.strftime("%Y-%m-%dT%H:%M:%SZ",time.gmtime()),**fields)
        self.log.append(item)
        self.put("stages.json",self.log)
        print(json.dumps(item,ensure_ascii=False),flush=True)

    def adb(self,*args, limit=50, check=True, binary=False):
        return call([*self.a,*args],limit,check,binary)

    def shell(self,*args,limit=45,check=True):
        return self.adb("shell",*args,limit=limit,check=check).strip()

    def shellq(self,args,limit=45,check=True):
        return self.shell(shlex.join([str(a) for a in args]),limit=limit,check=check)

    def as_app(self,*args,limit=45,check=True):
        return self.shellq(("run-as",APP,*args),limit=limit,check=check)

    def online(self):
        boot=self.shell("getprop","sys.boot_completed")
        require(boot=="1" and "RUNNING_UNLOCKED" in self.shell("dumpsys","activity","users"),"API30 guest not booted and unlocked")

    def offline(self, evidence=None):
        require(self.shell("settings","get","global","airplane_mode_on")=="1","guest is not in airplane mode")
        network=self.shell("dumpsys","connectivity")
        line=next((l.strip() for l in network.splitlines() if "Active default network:" in l),"")
        require(line=="Active default network: none",f"guest active route is not proved absent: {line}")
        if evidence:
            self.put(evidence,"airplane_mode_on=1\n"+line+"\n")

    def kvm(self):
        require(re.fullmatch(r"emulator-\d+",self.args.serial),"Use an explicit emulator serial, never a device alias")
        port=self.args.serial.split("-")[1]
        p=Path("/proc")/str(self.args.emulator_pid)
        argv=(p/"cmdline").read_bytes().split(b"\0")
        args=[x.decode(errors="replace") for x in argv if x]
        require(bool(args) and "qemu-system-x86" in Path(args[0]).name,"the supplied PID is not the runner's x86 QEMU process")
        require(f"@{self.args.avd_name}" in args or any(x=="-avd" and y==self.args.avd_name for x,y in zip(args,args[1:])),"QEMU AVD argument did not match")
        require(any(x in {"-port","-ports"} and y.split(",")[0]==port for x,y in zip(args,args[1:])),"QEMU port did not match the adb serial")
        links=[]
        for fd in (p/"fd").iterdir():
            try: links.append(os.readlink(fd))
            except FileNotFoundError: pass
        require("/dev/kvm" in links or any("kvm-vm" in t or "kvm-vcpu" in t for t in links),
                "no live KVM fd in the exact QEMU process")
        require(not any(x=="-accel" and y=="off" for x,y in zip(args,args[1:])) and "-no-accel" not in args,
                "software acceleration was explicitly selected")
        self.receipt["kvm"]={"actual_live_fd":True,"pid":self.args.emulator_pid,"port":int(port)}

    def package_path(self,pkg):
        raw=self.shell("pm","path",pkg,check=False)
        return [line.removeprefix("package:") for line in raw.splitlines() if line.startswith("package:")]

    def guest_sha(self,pkg):
        paths=self.package_path(pkg)
        require(len(paths)==1 and paths[0].endswith("/base.apk"),f"expected exactly one installed base.apk: {pkg}")
        h=self.shellq(("sha256sum",paths[0]),limit=190).split()[0]
        require(DIGEST.fullmatch(h),f"guest hash unreadable for {pkg}")
        return h

    def cert(self,apk):
        t=call([self.bt/"apksigner","verify","--verbose","--print-certs",apk],limit=130)
        require("Verified using v2 scheme (APK Signature Scheme v2): true" in t,"APK v2 was not verified")
        certs=re.findall(r"(?m)^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})$",t)
        require(len(certs)==1,"expected one verified certificate")
        return certs[0]

    def preflight(self):
        self.kvm()
        checkout=Path(self.args.checkout)
        require(checkout.is_dir() and not (checkout/".git").exists(),"pass the verified product archive directory, not a branch checkout")
        require(self.args.source_tree==TREE,"candidate tree is not the authorized 729adf2 product tree")
        witness_path=Path(self.args.source_witness)
        proof=json.loads(witness_path.read_text(encoding="utf-8"))
        read=lambda *keys:next((proof[k] for k in keys if k in proof),None)
        require(read("tree","source_tree","product_tree")==TREE,"source witness tree mismatch")
        require(read("product_commit","commit")==self.args.product_commit,"outer derivative product object differs")
        parent=read("parent","product_parent","base_commit")
        diff=read("diff_sha256","normalized_diff_sha256","product_diff_sha256")
        require(parent=="797f9c1a79ea2a19b0472d1a083514d497716134","unverified baseline parent")
        require(diff=="a750a28cb6e4b3809bc15220839f8305c25a7635a5a7be59668bc3ff04faf1e3","unverified normalized product diff")
        for f in ("settings.gradle.kts","app/build.gradle.kts",
                  "engine-lab/src/main/java/dev/aah/lab/FirstRunSample.kt",
                  "app/src/androidTest/java/dev/aah/StudioFirstRunInsetsDeviceTest.kt"):
            require((checkout/f).is_file(),"verified product archive is missing a target source file")
        self.receipt["source_witness"]={"tree":TREE,"product_commit":self.args.product_commit,"parent":parent,
                                       "normalized_diff_sha256":diff,"sha256":hash_file(witness_path)}
        overlay={"patch_sha256":"444c92097d0d666b1b92f501a2cc5ab8091930576705c2add20103562878de82", "original_test_sha256":"5d71e07e0d3853cbb87c0545c801544ad93a8bc2bd9177bc37ad4daad5222800",
                 "traced_test_sha256":"8ffff4d07b99dd833b50396d3b277f68569ec660695f4e0efcb92817748679f6"}
        require(proof.get("instrumentation_only")==overlay and
                hash_file(checkout/"app/src/androidTest/java/dev/aah/StudioFirstRunInsetsDeviceTest.kt")==overlay["traced_test_sha256"],
                "unexpected diagnostic test overlay")
        self.receipt["source_witness"]["instrumentation_only"]=overlay
        require(self.adb("emu","avd","name").splitlines()[0].strip()==self.args.avd_name,"Android AVD console identity mismatch")
        self.online()
        require(self.shell("getprop","ro.build.version.sdk")=="30","API30 is required")
        require(self.shell("getprop","ro.product.cpu.abi")=="x86_64","x86_64 is required")
        require(not self.package_path(COUNTER),"the sample already exists; refusing to test a stale install")
        for f in (Path(self.args.product),Path(self.args.android_test)):
            require(f.is_file(),f"missing APK: {f.name}")
        a,b=map(hash_file,(self.args.product,self.args.android_test))
        require((a,b)==(self.args.expected_product_sha,self.args.expected_test_sha),"host APK build-receipt SHA mismatch")
        sig=self.cert(self.args.product)
        require(sig==self.cert(self.args.android_test),"product and runner signature mismatch")
        if self.args.expected_cert:
            require(sig==self.args.expected_cert,"build-receipt certificate mismatch")
        self.offline("offline-preinstalled-device.txt")
        conf=self.shell("am","get-config")
        m=re.search(r"(?:^|-)w(\d+)dp",conf)
        require(m and 0<int(m[1])<600,"use actual narrow Android display (<600dp)")
        self.receipt.update({"width_dp":int(m[1]),"fingerprint":self.shell("getprop","ro.build.fingerprint"),
          "candidate_sha":{APP:a,TEST:b},"candidate_signer_sha":sig,
          "scope":"no product patch, no appop or direct counter installation, only synthetic/W-P-S actual DocumentsUI"})
        for pkg,h in ((APP,a),(TEST,b)):
            require(self.guest_sha(pkg)==h,f"exact installed APK mismatch for {pkg}")
        self.active=True
        require(not self.library_ids(),"expected fresh synthetic library (will not wipe state)")
        raw=self.as_app("sh","-c","if test -f shared_prefs/android-project.xml; then cat shared_prefs/android-project.xml; fi")
        if raw:
            project=ET.fromstring(raw)
            require(not any(n.get("name") in {"tree","workspace_tree","apk","appId"} and n.text for n in project),
                    "expected isolated fresh app with no original grant/project until synthetic QA establishes it")
        require(self.as_app("sh","-c","if test -f files/studio-task.json; then echo PRESENT; else echo ABSENT; fi")=="ABSENT",
                "unexpected task data in fresh profile; will not erase it")
        instrumentation=self.shell("pm","list","instrumentation")
        require(f"instrumentation:{TEST}/androidx.test.runner.AndroidJUnitRunner (target={APP})" in instrumentation,
                "inexact AndroidJUnitRunner target")
        require(self.as_app("sh","-c","if test -e cache/studio-ui-first-run-bars-v2.txt || "
                            "test -e cache/studio-ui-first-run-interactive-window-safe-area.png; "
                            "then echo PRESENT; else echo ABSENT; fi")=="ABSENT","stale window evidence")
        self.receipt["guest_exact_pair"]=True
        self.receipt["qemu_mainkeys"]=self.shell("getprop","qemu.hw.mainkeys")
        self.receipt["platform_jar_sha256"]=platform_pin(self.args.product)
        self.receipt["platform_jar_proof"]="PINNED_BY_SIGNED_APK_DESCRIPTOR"
        self.record("exact-installed",width_dp=int(m[1]),offline=True)

    def screen(self):
        self.seq+=1
        tmp=f"/data/local/tmp/aah-729-ui-{os.getpid()}-{self.seq}.xml"
        out=self.shell("uiautomator","dump",tmp,limit=20,check=False)
        require("dumped to:" in out and tmp in out and "ERROR" not in out,"no fresh Android accessibility tree")
        xml=self.adb("exec-out","cat",tmp,limit=15,binary=True)
        self.adb("shell","rm",tmp,limit=10,check=False)
        v=View(xml)
        self.latest=v
        return v

    def poll(self,predicate,limit=45, interval=1.1):
        last=None
        until=time.monotonic()+limit
        while time.monotonic()<until:
            try:
                v=self.screen()
                if predicate(v):
                    return v
                last=", ".join(v.words()[:14])
            except (RuntimeError,ET.ParseError,subprocess.TimeoutExpired) as e:
                last=str(e)
            time.sleep(interval)
        raise RuntimeError(f"approved Android UI state not reached in {self.phase}: {last}")

    def shot(self,name,view=None):
        img=self.adb("exec-out","screencap","-p",limit=25,binary=True)
        require(img.startswith(b"\x89PNG\r\n\x1a\n") and img.endswith(b"IEND\xaeB\x60\x82"),"incomplete PNG")
        self.put(name+".png",img)
        if view:
            self.put(name+".xml",view.raw)
        return sha(img)

    def touch(self,node):
        a,b,c,d=View.rect(node)
        require(c>a and d>b,"empty Android rectangle")
        self.shell("input","tap",str((a+c)//2),str((b+d)//2),limit=15)

    def key(self,k):
        self.shell("input","keyevent",str(k),limit=16)

    def tap(self,view, labels, packages, *, below=False):
        pool=view.matches(labels,packages)
        require(pool,f"missing actionable {labels!r}")
        if below:
            node=max(pool,key=lambda n:View.rect(n)[1])
        else:
            coords={View.rect(n) for n in pool}
            require(len(coords)==1,f"ambiguous Android control {labels!r}: {coords}")
            node=pool[0]
        self.touch(node)

    def sw_find(self,labels,packages,attempts=4):
        # Files may restore a lower scroll offset after granting W or opening a child.
        # Keep system DocumentsUI navigation unchanged; these swipes never tap a result.
        directions=(1,-1) if packages=={APP} else (1,)
        for direction in directions:
            for _ in range(attempts):
                v=self.poll(lambda v:v.belongs(packages),limit=26)
                if v.has(labels,packages):
                    return v
                width,height=self.geometry()
                start,stop=height*3//4,height*2//5
                if direction<0:
                    start,stop=stop,start
                self.shell("input","swipe",str(width*3//4),str(start),str(width*3//4),str(stop),"380",limit=17)
                time.sleep(.7)
        return self.poll(lambda v:v.has(labels,packages),limit=20)

    def geometry(self):
        if not hasattr(self,"size"):
            text=self.shell("wm","size")
            sizes=re.findall(r"(?:Physical|Override) size: (\d+)x(\d+)",text)
            require(bool(sizes),"display pixels unavailable")
            self.size=tuple(map(int,sizes[-1]))
        return self.size

    def native_insets(self):
        self.record("real-insets-instrumentation")
        args=("am","instrument","-w","-r","-e","studioUi","true","-e","studioFirstRunInsets","true",
              "-e","studioUiShots","true","-e","class",f"{J}#{METHOD}",
              f"{TEST}/androidx.test.runner.AndroidJUnitRunner")
        self.receipt["instrumentation"]="RUNNING"
        try:
            completed=subprocess.run([str(x) for x in (*self.a,"shell",*args)],capture_output=True,timeout=420)
        except subprocess.TimeoutExpired as timeout:
            self.receipt["instrumentation"]="ADB_TIMEOUT"
            partial=inset_result((timeout.stdout or b"").decode(errors="replace"))
            partial.update(status="FAIL",passed_count=0)
            self.receipt["insets"]=partial
            raise
        except Exception:
            self.receipt["instrumentation"]="ADB_NOT_COMPLETED"
            raise
        raw=completed.stdout.decode(errors="replace")
        self.put("insets-runner.log",raw)
        if completed.stderr:
            self.put("insets-runner-stderr.txt",completed.stderr)
        result=inset_result(raw,completed.stderr.decode(errors="replace"))
        result["adb_exit"]=completed.returncode
        if completed.returncode != 0:
            result.update(status="FAIL",passed_count=0)
        result["output_sha256"]=sha(completed.stdout)
        if result["status"]!="PASS":
            self.receipt["instrumentation"]="RUNNER_FAILED"
        self.receipt["insets"]=result
        # The cache belongs to a fresh test install. A missing diagnostic cannot
        # supply a positive assertion or overwrite a failure from the runner.
        if result["started"] and result["finished"] and result["final_codes"]==[-1]:
            try:
                frame=self.adb("exec-out","run-as",APP,"head","-c","193","cache/studio-ui-first-run-bars-v2.txt",
                               limit=12,binary=True)
                result["measured_bars"]=measured_bars(frame)
            except (RuntimeError,OSError,subprocess.TimeoutExpired):
                result["measured_bars"]=None
        require(completed.returncode==0 and result["status"]=="PASS","real first-run safe area did not complete one test")
        self.receipt["instrumentation"]="SCREENSHOT_PENDING"
        result["artifact"]="read_failed"
        photo=self.adb("exec-out","run-as",APP,"cat","cache/studio-ui-first-run-interactive-window-safe-area.png",binary=True)
        result["artifact"]="invalid_png"
        require(valid_insets_png(photo),"no fresh inset screenshot")
        self.put("native-insets.png",photo)
        result["artifact"]="verified"
        self.receipt["instrumentation"]="PASS_1_OF_1_ZERO_SKIPS"
        self.put("native-insets-system.txt","\n".join(l.strip() for l in self.shell("dumpsys","window","displays").splitlines()
                 if re.search(r"ITYPE_(STATUS_BAR|NAVIGATION_BAR|TOP_DISPLAY_CUTOUT) frame",l))+"\n")

    def seed(self):
        self.record("synthetic-project-seed")
        root=self.out/"synthetic-seed"
        files={"settings.gradle.kts":b'rootProject.name = "QA729Original"\ninclude(":app")\n',
          "app/build.gradle.kts":b'android { namespace = "dev.aah.fixture.qa729original" }\n',
          "app/src/main/AndroidManifest.xml":b'<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:label="QA729 Original"/></manifest>\n',
          "app/src/main/assets/aah-qa-marker.txt":SOURCE_MARKER}
        for case in (W,S):
            require(self.shellq(("sh","-c",f"if test -e /sdcard/{case}; then echo EXISTS; else echo ABSENT; fi"))=="ABSENT",
                    f"synthetic directory already exists: {case}")
        for rel,data in files.items():
            local=root/rel
            local.parent.mkdir(parents=True,exist_ok=True)
            local.write_bytes(data)
            guest=f"/sdcard/{P_PATH}/{rel}"
            self.shellq(("mkdir","-p",str(Path(guest).parent)))
            self.adb("push",local,guest,limit=35)
        require(self.shell("sha256sum",SOURCE_PATH).split()[0]==sha(SOURCE_MARKER),"synthetic seed marker differs")

    def goto_projects(self):
        self.shell("am","start","-n",f"{APP}/.MainActivity",limit=35)
        v=self.poll(lambda v:v.has(PROJECTS,{APP}),limit=65)
        self.tap(v,PROJECTS,{APP},below=True)
        return self.poll(lambda v:v.has(("选择工作区","Choose workspace","打开工程","Open project")+CHANGE_WP,{APP}),limit=50)

    def revisit_project_sample(self):
        # Selecting a project returns to the conversation; do not relaunch MainActivity.
        v=self.poll(lambda v:v.has(PROJECTS,{APP}),limit=45)
        self.tap(v,PROJECTS,{APP},below=True)

        def projects(v):
            # The page header and the bottom tab share the same title. If the action
            # rows are clipped, require both areas before scrolling the saved page.
            return v.has(CHANGE_WP,{APP}) or len({View.rect(n)[1] for n in v.matches(PROJECTS,{APP})})>1

        seen_change=False
        def ready(v):
            nonlocal seen_change
            if not projects(v):
                return False
            seen_change=seen_change or v.has(CHANGE_WP,{APP})
            return seen_change and v.has(INTRO,{APP})

        v=self.poll(projects,limit=45)
        if ready(v):
            return v
        width,height=self.geometry()
        # StudioShell restores the previous Projects scroll position. Scan both
        # directions and allow the change controls and the sample to be in different frames.
        for start,stop in ((height*3//4,height*2//5),(height*2//5,height*3//4)):
            for _ in range(4):
                self.shell("input","swipe",str(width*3//4),str(start),
                           str(width*3//4),str(stop),"380",limit=17)
                time.sleep(.7)
                v=self.poll(projects,limit=26)
                if ready(v):
                    return v
        return self.poll(ready,limit=20)

    def docs_current(self,v,target):
        return v.current_directory()==target

    def picker_step(self,step):
        require(step in PICK_STEPS,"unknown picker stage")
        if getattr(self,"picker",None) is not None:
            self.picker["stage"]=step
            self.picker["fault"]="not_observed"

    def picker_frame(self,v,leaf):
        if getattr(self,"picker",None) is None:
            return
        self.picker.update(window=v.picker_window(),directory=(v.current_directory()==leaf),
                           drawer=v.drawer_open(),folder=(v.docs_row(leaf) is not None),
                           use_folder=v.tree_action()[0],consent=v.tree_consent(leaf)[0])

    def picker_poll(self,step,check,leaf,limit=35):
        self.picker_step(step)
        end=time.monotonic()+limit
        fault="state_timeout"
        while time.monotonic()<end:
            try:
                v=self.screen()
            except subprocess.TimeoutExpired:
                fault="adb_timeout"
            except ET.ParseError:
                fault="malformed_accessibility_frame"
            except RuntimeError:
                fault="no_accessibility_frame"
            else:
                self.picker_frame(v,leaf)
                if check(v):
                    return v
                fault="state_timeout"
            time.sleep(.7)
        raise PickerBlocked(fault)

    def storage_label(self):
        name=self.shell("settings","get","global","device_name")
        # AOSP ExternalStorageProvider uses Settings.Global.DEVICE_NAME, not ro.product.model.
        return (name,) if name and name!="null" else (
            "Internal storage","Internal shared storage","内部存储","内部存储空间","内部共享存储空间")

    def roots(self,v,leaf):
        labels=self.storage_label()
        self.picker_step("storage_root")
        if not v.drawer_open():
            def drawer_button(u):
                items=[n for n in u.matches(ROOT_BUTTON,DOCS) if n.get("clickable")=="true"
                       and any(u.resource(q,"toolbar") for q in u.ancestors(n))]
                return u.unique(items)
            v=self.picker_poll("storage_root",lambda u:u.drawer_open() or drawer_button(u) is not None,leaf,24)
            if not v.drawer_open():
                self.touch(drawer_button(v))
        v=self.picker_poll("storage_root",lambda u:u.primary_root(labels) is not None,leaf,30)
        self.touch(v.primary_root(labels))
        return self.picker_poll("storage_root",lambda u:not u.drawer_open() and match(u.current_directory(),labels),leaf,32)

    def find_dir(self,v,leaf,parent):
        self.picker_step("find_child")
        width,height=self.geometry()
        def in_parent(u):
            return u.picker_window()=="documents_ui" and u.current_directory()==parent
        for start,stop in ((height*3//4,height*2//5),(height*2//5,height*3//4)):
            for attempt in range(4):
                require(in_parent(v),"DocumentsUI navigated away from the verified parent")
                if v.docs_row(leaf) is not None:
                    return v
                self.picker_frame(v,leaf)
                self.shell("input","swipe",str(width*3//4),str(start),str(width*3//4),str(stop),"380",limit=17)
                v=self.picker_poll("find_child",in_parent,leaf,18)
        return self.picker_poll("find_child",lambda u:in_parent(u) and u.docs_row(leaf) is not None,leaf,20)

    def enter_dir(self,v,leaf):
        self.picker_step("enter_child")
        row=v.docs_row(leaf)
        if row is None:
            raise PickerBlocked("ambiguous_controls")
        self.touch(row)
        return self.picker_poll("enter_child",lambda u:self.docs_current(u,leaf),leaf,35)

    def create_s_in_documentsui(self):
        self.record("actual-native-create-S")
        v=self.picker_poll("await_picker",lambda u:u.picker_window()=="documents_ui",S,48)
        v=self.roots(v,S)
        parent=v.current_directory()
        require(parent is not None,"cannot prove primary storage before creating S")
        v=self.find_dir(v,W,parent)
        ask=("New folder","Create folder","Create new folder","新建文件夹","创建文件夹")
        if not v.has(ask,DOCS):
            more=("More options","更多选项")
            if v.has(more,DOCS):
                self.tap(v,more,DOCS)
                v=self.poll(lambda u:u.has(ask,DOCS),limit=18)
        self.tap(v,ask,DOCS)
        opened=self.poll(lambda u:u.create_dialog() is not None,limit=25)
        field=opened.create_dialog()[0]
        self.touch(field)
        if field.get("text") and field.get("showing-hint-text")!="true":
            # Clear only the positively identified native dialog input, never an app field.
            self.key("123")
            n=len(field.get("text"))
            require(n<65,"unexpected default text in native create-folder editor")
            self.shell("input","keyevent",*(["67"]*n),limit=20)
        self.shell("input","text",S,limit=20)
        def named(u):
            dialog=u.create_dialog()
            return dialog is not None and dialog[0].get("text")==S and dialog[1] is not None
        ready=self.poll(named,limit=26)
        self.shot("06-S-create-in-native-Files",ready)
        ready=self.poll(named,limit=15)
        self.touch(ready.create_dialog()[1])

        v=self.poll(lambda u:u.belongs(DOCS) and (self.docs_current(u,S) or u.docs_row(S) is not None),limit=36)
        if not self.docs_current(v,S):
            v=self.enter_dir(v,S)
        require(self.docs_current(v,S),"unexpected visible DocumentsUI folder after create")
        contents=self.shellq(("sh","-c",f"test -d /sdcard/{S} && find /sdcard/{S} -mindepth 1 -maxdepth 1"))
        require(not contents,"new synthetic S is not genuinely empty")
        self.shot("06-S-empty-native-directory",v)
        self.receipt["native_created_empty_S"]=True

    def grant(self,path,stage):
        scope=PICK_SCOPES.get(stage)
        parts=path.split("/")
        require((scope in ("W","P","S") and path=={"W":W,"P":P_PATH,"S":S}.get(scope)) or
                (scope=="CHILD" and len(parts)==2 and parts[0]==S and HEX_CHILD.fullmatch(parts[1])),
                "invalid fixture picker path")
        traces=self.receipt.setdefault("picker_steps",{})
        require(scope not in traces,"refusing to replay a system picker action")
        rec={"stage":"await_picker","window":"not_observed","fault":"not_observed"}
        traces[scope]=self.picker=rec
        leaf=parts[-1]
        try:
            # Recents or the roots drawer can legitimately appear before any "use" button.
            v=self.picker_poll("await_picker",lambda u:u.picker_window()=="documents_ui",leaf,55)
            rec["picker_opened"]=True
            v=self.roots(v,leaf)
            rec["primary_root_opened"]=True
            for part in parts:
                parent=v.current_directory()
                require(parent is not None,"unknown DocumentsUI current path")
                v=self.enter_dir(self.find_dir(v,part,parent),part)
            v=self.picker_poll("tree_action",lambda u:self.docs_current(u,leaf) and u.tree_action()[0]=="ready",leaf,35)
            rec["target_directory_confirmed"]=True
            self.picker_step("tap_use")
            self.touch(v.tree_action()[1])
            rec["use_tapped"]=True
            v=self.picker_poll("await_consent",lambda u:u.tree_consent(leaf)[0]=="ready",leaf,38)
            rec["consent_bound"]=True
            self.picker_step("consent_image")
            self.shot(stage+"-native-consent",v)
            v=self.picker_poll("await_consent",lambda u:u.tree_consent(leaf)[0]=="ready",leaf,12)
            self.picker_step("tap_allow")
            self.touch(v.tree_consent(leaf)[1])
            rec["allow_tapped"]=True
            app=self.picker_poll("await_return",lambda u:u.picker_window()=="aah",leaf,66)
            self.picker_step("returned")
            rec["returned_to_aah"]=True
            return app
        except PickerBlocked as error:
            rec["fault"]=error.fault
            raise
        except subprocess.TimeoutExpired:
            rec["fault"]="adb_timeout"
            raise
        except Exception:
            rec["fault"]="other_error"
            raise
        finally:
            self.picker=None

    def verify_first_workspace_callback(self):
        rec=self.receipt["picker_steps"]["W"]
        rec["stage"]="verify_workspace"
        end=time.monotonic()+24
        while time.monotonic()<end:
            try:
                seen=self.observe("01-W-after-native-consent")
            except (RuntimeError,ET.ParseError,subprocess.TimeoutExpired):
                time.sleep(.8)
                continue
            pref, grants=seen["project"],seen["grants"]
            rec["workspace_pref_matches"]=self.root(pref["workspace_tree"])==f"primary:{W}"
            rec["persisted_read_write"]=grants.get(f"primary:{W}",{}).get("persisted")==3
            if rec["workspace_pref_matches"] and rec["persisted_read_write"]:
                require(pref["tree"] is None and pref["apk"] is None and pref["appId"] is None
                        and seen["marker_sha"]==sha(SOURCE_MARKER) and seen["task"]=="NO_TASK_STATE_FILE",
                        "workspace consent altered unrelated initial state")
                rec.update(stage="returned",fault="not_observed")
                return
            time.sleep(.8)
        rec["fault"]="state_timeout"
        raise PickerBlocked("state_timeout")

    def cancel_picker(self):
        for _ in range(5):
            v=self.poll(lambda u:u.belongs(DOCS) or u.has(CHOOSE,{APP}),limit=35)
            if v.has(CHOOSE,{APP}) and not v.belongs(DOCS):
                return v
            require(v.belongs(DOCS),"refusing Back outside native picker")
            self.key("4")
            time.sleep(.6)
        raise RuntimeError("native picker cancellation did not return to first-run dialog")

    def grants(self):
        raw=self.shell("dumpsys","activity","permissions")
        out={}
        names=(f"primary:{W}",f"primary:{P_PATH}",f"primary:{S}")
        prefix=f"primary:{S}/"
        for entry in re.split(r"(?m)(?=^[ \t]*UriPermission\{)",raw):
            # AOSP API 30 dumps the source user and distinguishes prefix tree grants.
            head=re.match(r"[ \t]*UriPermission\{[0-9a-f]+ (content://\S+) \[user 0\]( \[prefix\])?\}[ \t]*(?:\n|$)",entry)
            if not head or not re.search(rf"(?m)^[ \t]*targetUserId=0 sourcePkg=\S+ targetPkg={re.escape(APP)}[ \t]*$",entry):
                continue
            uri=self.root(head[1])
            if uri not in names and not (uri and uri.startswith(prefix) and HEX_CHILD.fullmatch(uri[len(prefix):])):
                continue
            # A same-scope non-prefix record must not count as absence after Force-stop.
            require(head[2] is not None,"non-prefix grant for a scoped Android tree")
            bits={k:int(v,16) for k,v in re.findall(r"\b(mode|owned|persistable|persisted)=(0x[0-9a-fA-F]+)",entry)}
            require("persisted" in bits and uri not in out,"ambiguous scoped Android permission")
            out[uri]=bits
        return out

    def observe(self,stage):
        p=self.adb("exec-out","run-as",APP,"cat","shared_prefs/android-project.xml",binary=True)
        root=ET.fromstring(p)
        wanted=("tree","name","workspace_tree","workspace_name","apk","appId","apkChange","apkCustomSigning")
        fields={x:None for x in wanted}
        fields.update({n.get("name"):n.text if n.tag=="string" else n.get("value") for n in root if n.get("name") in wanted})
        marker=self.shell("sha256sum",SOURCE_PATH).split()[0]
        task=self.as_app("sh","-c","if test -f files/studio-task.json; then sha256sum files/studio-task.json; else echo NO_TASK_STATE_FILE; fi")
        value={"prefs_sha":sha(p),"project":fields,"grants":self.grants(),"marker_sha":marker,"task":task}
        self.put(stage+".json",value)
        return value

    @staticmethod
    def root(uri):
        # Picker grants and saved W/P/explicit-child selections are pure tree URIs.
        if not isinstance(uri,str) or not uri.startswith(EXTERNAL_TREE):
            return None
        encoded=uri[len(EXTERNAL_TREE):]
        doc=unquote(encoded)
        return doc if doc.startswith("primary:") and quote(doc,safe="")==encoded else None

    @staticmethod
    def archived_child(uri,child):
        # A generated child is a document within the transient S tree, not a pure tree grant.
        tree=quote(f"primary:{S}",safe="")
        document=quote(f"primary:{S}/{child}",safe="")
        return bool(HEX_CHILD.fullmatch(child) and uri==f"{EXTERNAL_TREE}{tree}/document/{document}")

    def check_wp(self, state, project):
        p,g=state["project"],state["grants"]
        require(self.root(p["workspace_tree"])==f"primary:{W}" and self.root(p["tree"])==project,"current workspace/project changed unexpectedly")
        require(p["apk"] is None and p["appId"] is None,"old main slot populated unexpectedly")
        require(g.get(f"primary:{W}",{}).get("persisted")==3 and g.get(f"primary:{P_PATH}",{}).get("persisted")==3,"original workspace/project persisted read/write grants not intact")
        require(state["marker_sha"]==sha(SOURCE_MARKER) and state["task"]=="NO_TASK_STATE_FILE","original marker or empty synthetic task state changed")

    def compose_cache(self):
        return self.as_app("sh","-c","if test -d code_cache/compose-sdk; then echo PRESENT; else echo ABSENT; fi")

    def library_ids(self):
        t=self.as_app("sh","-c","if test -d files/library; then ls -1 files/library; fi")
        return {v for v in t.splitlines() if VERSION_ID.fullmatch(v)}

    def runtime(self, key):
        p=self.shell("pidof",APP,check=False).strip()
        val={"compose_cache":self.compose_cache(),"kotlin_runtime":self.as_app("sh","-c","if test -d code_cache/aah-kotlin; then du -sk code_cache/aah-kotlin; find code_cache/aah-kotlin -mindepth 1 -maxdepth 1 -type d; else echo ABSENT; fi"),"app_pid":p}
        if p.isdigit():
            procs=self.shell("ps","-A","-o","PID,PPID,ETIME,TIME,ARGS")
            val["child_processes"]=[re.sub(r"-Djava\.class\.path=\S+","[compiler classpath omitted]",l.strip()) for l in procs.splitlines()
                if (len(l.split(None,2))>=2 and l.split(None,2)[1]==p) or f"{APP}:java_tests" in l]
        self.put(key+".json",val)
        require(val["compose_cache"]=="ABSENT","native flow unexpectedly prepared full Compose SDK cache")
        return val

    def user_build(self):
        self.seed()
        self.record("enter-projects")
        v=self.goto_projects()
        v=self.sw_find(("选择工作区","Choose workspace"),{APP})
        self.tap(v,("选择工作区","Choose workspace"),{APP})
        self.record("allow-original-workspace")
        self.grant(W,"01-W")
        self.record("verify-workspace-callback")
        self.verify_first_workspace_callback()
        self.record("open-original-project-picker")
        v=self.sw_find(("打开工程","Open project"),{APP})
        self.tap(v,("打开工程","Open project"),{APP})
        self.record("allow-original-project")
        self.grant(P_PATH,"02-P")
        self.poll(lambda u:u.has((P,f"切换工作区，当前为{P}"),{APP}),limit=45)
        p_uri=f"primary:{P_PATH}"
        self.record("verify-original-project")
        baseline=self.observe("03-WP-baseline")
        self.check_wp(baseline,p_uri)
        require(f"primary:{S}" not in baseline["grants"],"S had a prior grant")
        self.record("real-W-P-ready")
        self.record("return-to-projects")
        v=self.revisit_project_sample()
        self.tap(v,INTRO,{APP})
        v=self.poll(lambda v:v.has(CHOOSE,{APP}),limit=35)
        self.tap(v,CHOOSE,{APP})
        p=self.poll(lambda u:u.belongs(DOCS),limit=45)
        self.receipt["chooser_tap_opened_picker"]=True
        self.shot("04-picker-before-cancel",p)
        self.record("cancel-and-verify-picker")
        self.shot("05-return-after-real-cancel",self.cancel_picker())
        cancelled=self.observe("05-cancelled-state")
        require(cancelled==baseline,"cancelling native picker altered original grants, prefs, marker or task")
        self.receipt["cancel_preserves_w_p_marker_and_task"]=True
        before=self.library_ids()
        require(not before and not self.package_path(COUNTER),"unexpected prior sample archive/install")
        self.offline("06-offline-before-s-allow.txt")
        cache_before=self.runtime("06-caches-before-s-allow")
        v=self.poll(lambda v:v.has(CHOOSE,{APP}),limit=30)
        self.tap(v,CHOOSE,{APP})
        self.record("native-S-selection")
        self.create_s_in_documentsui()
        self.grant(S,"06-S")
        self.record("native-S-allowed")
        self.record("verify-temporary-grant")
        one=self.observe("07-runtime-S-WP")
        self.check_wp(one,p_uri)
        scope=one["grants"].get(f"primary:{S}",{})
        require(scope.get("mode")==3 and scope.get("persisted")==0,"S needs actual transient read/write, never a persisted parent")
        self.receipt["independent_s_temporary_read_write_no_persist"]=True
        self.record("wait-for-sample")
        end=time.monotonic()+self.args.build_wait
        child=None
        sample=0
        while time.monotonic()<end:
            gs=self.shellq(("find",f"/sdcard/{S}","-maxdepth","1","-mindepth","1","-type","d"),check=False)
            leaves=[Path(n).name for n in gs.splitlines() if HEX_CHILD.fullmatch(Path(n).name)]
            require(len(leaves)<=1,"more than one generated sample")
            if leaves:
                child=leaves[0]
            try:
                v=self.screen()
            except (ET.ParseError,RuntimeError,subprocess.TimeoutExpired):
                v=None
            if v is not None and v.has(FAIL,{APP},prefix=True):
                self.shot("08-native-build-failed",v)
                self.runtime("08-build-failed-cache")
                raise RuntimeError("production sample build displayed terminal failure: "+" / ".join(v.words({APP})[-12:]))
            if v is not None and v.has(READY,{APP},prefix=True):
                require(child is not None and v.contains(child,{APP}),"ready UI did not identify this new SAF child")
                self.shot("08-native-build-ready",v)
                break
            self.runtime(f"08-runtime-sample-{sample:03d}")
            sample+=1
            time.sleep(8)
        else:
            raise RuntimeError("AAH did not reach genuine READY before outer inspection deadline")
        cache_after=self.runtime("09-caches-after-build")
        require(cache_before["compose_cache"]==cache_after["compose_cache"]=="ABSENT",
                "Compose SDK must remain absent before and after the real native build")
        self.receipt["compose_cache_not_extracted"]=True
        self.offline("09-offline-after-native-build.txt")
        after=self.observe("09-WP-after-build-before-open")
        self.check_wp(after,p_uri)
        require(after["prefs_sha"]==baseline["prefs_sha"] and after["grants"].get(f"primary:{S}",{}).get("persisted",0)==0,
                "original project changed or S acquired persistence before explicit child selection")
        self.record("native-build-ready",child=child)
        return child,before

    def archive(self,child,before):
        self.record("verify-sample-archive")
        new=self.library_ids()-before
        require(len(new)==1,"no single new Studio archive")
        id=next(iter(new))
        raw=self.adb("exec-out","run-as",APP,"cat",f"files/library/{id}/version.json",binary=True)
        data=json.loads(raw)
        require(data["id"]==id and data["name"]==child and self.archived_child(data["project"],child),"wrong Work/version/scope")
        require(data["packageName"]==COUNTER and data["omitted"]=="","archive package or source snapshot incomplete")
        junit=data["tests"].splitlines()
        require(len(junit)==2 and re.fullmatch(r"JUnit .+ \(isolated Android process\)",junit[0])
                and junit[1]=="Tests run: 2, Failures: 0","not a true isolated Android JUnit 2/0/0 receipt")
        q="dev/aah/sample/counter"
        expected={"settings.gradle.kts","build.gradle.kts","gradle.properties","app/build.gradle.kts","app/src/main/AndroidManifest.xml",
                  "app/src/main/res/values/strings.xml",f"app/src/main/kotlin/{q}/Counter.kt",
                  f"app/src/main/java/{q}/MainActivity.java",f"app/src/test/java/{q}/CounterTest.java"}
        require(set(data["source"])==expected,"native snapshot does not contain exactly the expected nine files")
        for p,h in data["source"].items():
            now=self.shellq(("sha256sum",f"/sdcard/{S}/{child}/{p}")).split()[0]
            require(DIGEST.fullmatch(h) and now==h,f"source snapshot differs: {p}")
        self.receipt["nine_source_hashes_match"]=True
        logical=f"{COUNTER}-debug.apk"
        expect=data["files"][logical]
        require(DIGEST.fullmatch(expect),"malformed archive artifact hash")
        stored=sha(logical.encode())+".apk"
        apk=self.out/"native-counter-from-library.apk"
        self.put(apk.name,self.adb("exec-out","run-as",APP,"cat",f"files/library/{id}/files/{stored}",binary=True,limit=85))
        sign=data["certificate"].replace(":","").lower()
        require(hash_file(apk)==expect and self.cert(apk)==sign,"archive APK digest or certificate differs")
        badging=call([self.bt/"aapt2","dump","badging",apk],limit=35)
        self.put("counter-badging.txt","\n".join(l for l in badging.splitlines() if l.startswith(("package:","sdkVersion:","targetSdkVersion:","launchable-activity:")))+"\n")
        require(f"name='{COUNTER}' versionCode='1' versionName='1.0'" in badging and not self.package_path(COUNTER),
                "counter package/version incorrect or already installed without confirmation")
        self.put("counter-version.json",raw)
        self.receipt.update({"built_in_junit":"PASS_2_OF_2_ZERO_FAILURES_ZERO_SKIPS",
                             "junit":{"status":"PASS","tests_run":2,"failures":0,"skipped":0,"isolated_android_process":True},
                             "sample_apk_sha":expect,"sample_certificate_sha":sign,"sample_source_hashes":data["source"]})
        self.record("real-JUnit-and-archive-verified",archive_id=id,sha256=expect)
        return expect

    def install_counter(self,expect):
        self.record("normal-Android-package-confirmation")
        v=self.sw_find(INSTALL,{APP})
        self.tap(v,INSTALL,{APP})
        confirmed=False
        authenticated_source=False
        repeated=False
        end=time.monotonic()+155
        while time.monotonic()<end:
            try:
                u=self.screen()
            except (RuntimeError,ET.ParseError,subprocess.TimeoutExpired):
                time.sleep(.8)
                continue
            if not confirmed and u.has(("Install","安装"),INSTALLER) and u.contains("AAH 计数器",INSTALLER):
                self.shot("10-real-Android-install-confirmation",u)
                self.tap(u,("Install","安装"),INSTALLER)
                confirmed=True
            elif not confirmed and u.has(("Settings","设置"),INSTALLER) and any(u.contains(txt,INSTALLER) for txt in ("unknown apps","unknown sources","未知应用","未知来源")):
                require(u.contains("AAH",INSTALLER),"unknown-source prompt not bound to AAH")
                self.shot("10-unknown-source-prompt",u)
                self.tap(u,("Settings","设置"),INSTALLER)
            elif not confirmed and u.has(("Allow from this source","允许来自此来源","允许安装应用"),{SETTINGS}):
                require(u.contains("AAH", {SETTINGS}),"unknown-source settings are not scoped to AAH")
                allowed=("Allow from this source","允许来自此来源","允许安装应用")
                matches=u.matches(allowed,{SETTINGS})
                already=any(n.get("checked")=="true" for n in u.rows if n.get("package")==SETTINGS and n.get("checkable")=="true")
                if not already:
                    self.tap(u,allowed,{SETTINGS})
                    time.sleep(.7)
                self.shot("10-AAH-source-approved-in-system-settings")
                self.key("4")
                authenticated_source=True
            elif not confirmed and authenticated_source and not repeated and u.has(INSTALL,{APP}):
                self.tap(u,INSTALL,{APP})
                repeated=True
            elif confirmed and u.has(OPEN,{APP}):
                break
            elif confirmed and u.has(("Done","完成"),INSTALLER) and u.contains("AAH",INSTALLER):
                self.tap(u,("Done","完成"),INSTALLER)
            time.sleep(.7)
        else:
            raise RuntimeError("actual Android confirmation or AAH's own Open Counter control was not observed")
        require(confirmed and self.guest_sha(COUNTER)==expect,"real install or installed artifact SHA did not match build")
        self.receipt["installer"]="PASS_REAL_SYSTEM_CONFIRMATION_AND_IDENTICAL_INSTALLED_APK"
        self.receipt["actual_install"]={"real_system_confirmation":True,"installed_apk_sha":expect}
        self.record("open-counter")
        self.tap(u,OPEN,{APP})
        for value in range(3):
            screen=self.poll(lambda v:v.has((f"Count: {value}",),{COUNTER}) and v.has(("加 1",),{COUNTER}),limit=38)
            self.shot(f"11-counter-{value}",screen)
            self.receipt["real_counts"].append(value)
            if value<2:
                self.tap(screen,("加 1",),{COUNTER})
        self.record("real-counter-0-1-2",count=self.receipt["real_counts"],same_installed_sha=expect)

    def child_force_stop(self,child):
        self.key("4")
        self.record("explicit-child-SAF-and-force-stop")
        v=self.sw_find(CHILD,{APP})
        self.tap(v,CHILD,{APP})
        self.grant(f"{S}/{child}","12-explicit-child")
        # The sample dialog also prints the generated child name; wait for
        # StudioProjects to be foreground again before checking its project card.
        self.poll(lambda u:u.has(PROJECTS,{APP}) and not u.has_label(CHILD+OPEN,{APP}),limit=45)
        self.sw_find((child,),{APP})
        uri=f"primary:{S}/{child}"
        post=self.observe("12-after-explicit-child")
        self.check_wp(post,uri)
        require(post["grants"].get(uri,{}).get("persisted")==3 and post["grants"].get(f"primary:{S}",{}).get("persisted",0)==0,
                "explicit child/temporary parent are not separated")
        pid=self.shell("pidof",APP,check=False)
        require(re.fullmatch(r"\d+",pid),"no live AAH process before force-stop")
        self.record("verify-force-stop")
        self.shell("am","force-stop",APP)
        for _ in range(12):
            if not self.shell("pidof",APP,check=False):
                break
            time.sleep(.4)
        else:
            raise RuntimeError("AAH remained alive after the true Force-stop")
        final=self.observe("13-after-true-force-stop")
        self.check_wp(final,uri)
        require(final["grants"].get(uri,{}).get("persisted")==3 and f"primary:{S}" not in final["grants"],
                "after force-stop S is retained or the deliberately persisted child was lost")
        self.offline("13-offline-after-force-stop.txt")
        self.receipt["force_stop"]="PASS_PID_GONE_PARENT_GONE_W_P_CHILD_RETAINED"
        self.put("force-stop.txt",f"before_pid={pid}\nafter_pid=\n")

    def run(self):
        self.preflight()
        self.native_insets()
        child,before=self.user_build()
        expect=self.archive(child,before)
        self.install_counter(expect)
        self.child_force_stop(child)
        self.record("complete",tests_run=2,skipped=0)
        self.receipt["last_phase"]=self.phase
        self.receipt["status"]="PASS"

    def finish(self,error):
        if error is not None:
            self.put("failure-detail.txt",str(error)+"\n")
            status="BLOCKED" if self.phase in {"preflight","exact-installed"} or isinstance(error,subprocess.TimeoutExpired) else "FAIL"
            self.receipt.update(status=status,last_phase=self.phase,error_kind=type(error).__name__)
            self.receipt.setdefault("insets",{"status":"NOT_REACHED"})
            if self.receipt["insets"].get("status") is None:
                self.receipt["insets"]["status"]="FAIL"
            if self.active:
                try: self.shot("failed-current-screen",self.latest)
                except Exception: pass
        self.receipt["private_evidence_sha256"]={str(p.relative_to(self.out)):hash_file(p) for p in sorted(self.out.rglob("*")) if p.is_file()}
        self.summary_path.write_text(json.dumps(self.receipt,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")

def cli(argv=None):
    ap=argparse.ArgumentParser(description=__doc__)
    for name in ("checkout","source-tree","source-witness","product-commit","serial","avd-name","sdk","product","android-test","out","expected-product-sha","expected-test-sha"):
        ap.add_argument("--"+name,required=True)
    ap.add_argument("--emulator-pid",type=int,required=True,help="PID of exact runner-owned qemu-system-x86_64, with real KVM fd")
    ap.add_argument("--build-tools",default="36.0.0")
    ap.add_argument("--expected-cert")
    ap.add_argument("--build-wait",type=int,default=900,help="outer observation ceiling; does not affect app compiler timeouts")
    a=ap.parse_args(argv)
    for h in (a.expected_product_sha,a.expected_test_sha,a.expected_cert):
        if h is not None and not DIGEST.fullmatch(h):
            ap.error("all expected digests must be lowercase SHA-256")
    if not re.fullmatch(r"[0-9a-f]{40}",a.product_commit):
        ap.error("the derivative product object must be an exact full Git SHA")
    if not 120<=a.build_wait<=1800:
        ap.error("outer device observation must be 120–1800 seconds")
    qa=QA(a)
    error=None
    try:
        qa.run()
    except Exception as e:
        error=e
        # Never print raw pytest, adb, frame data, filenames or exceptions into Actions logs.
        print(json.dumps({"status":"STOPPED","last_phase":qa.phase,"error_kind":type(e).__name__}),file=sys.stderr,flush=True)
    finally:
        qa.finish(error)
    return int(error is not None)

if __name__=="__main__":
    sys.exit(cli())
