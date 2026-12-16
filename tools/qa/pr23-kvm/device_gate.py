#!/usr/bin/env python3
"""Release-signing gate for a disposable Android 11 x86_64 AVD; no model/worker/install."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import tempfile
import time
import urllib.parse
import uuid
from xml.etree import ElementTree as ET
import zipfile
import zlib


APP = "dev.aah"
DOCS = "com.android.documentsui"
PROJECT = "AAHReleaseFixture"
PACKAGE = "dev.aah.fixture.releasegate"
PROVIDER = "com.android.externalstorage.documents"
ALIAS = "aah-release-fixture"
JKS = "aah-deny-fixture.jks"
P12 = "aah-java17-one.p12"
DEST = f"/sdcard/{PROJECT}"
APPROVAL = "使用自有密钥签名本次 APK？"
CASES = (
    "native-jks-refused",
    "native-p12-imported",
    "ordinary-debug-apk-archived",
    "explicit-sign-rejected-and-approved-apk-archived",
)
SHOTS = {
    "jks-refused", "p12-imported", "saf-confirmation", "debug-archive",
    "signing-confirmation", "signing-rejected", "signed-archive",
}
HEX = re.compile(r"[a-f0-9]{64}\Z")
UUID = re.compile(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}\Z")
BOUND = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
PROJECT_FILES = (
    "settings.gradle.kts", "build.gradle.kts", "gradle.properties", "qa-scope-marker.txt",
    "app/build.gradle.kts", "app/src/main/AndroidManifest.xml",
    "app/src/main/res/values/strings.xml",
    "app/src/main/kotlin/dev/aah/fixture/releasegate/Counter.kt",
    "app/src/main/kotlin/dev/aah/fixture/releasegate/MainActivity.kt",
    "app/src/test/kotlin/dev/aah/fixture/releasegate/CounterTest.kt",
)


class GateError(Exception):
    pass


def require(condition, tag):
    if not condition:
        raise GateError(tag)


def sha(path):
    with open(path, "rb") as data:
        return hashlib.file_digest(data, "sha256").hexdigest()


def normcert(text):
    return re.sub(r"[\s:：]", "", text).lower()


def label(node, text):
    a = node.attrib
    return a.get("text") == text or a.get("content-desc") == text


def hastext(node, text):
    a = node.attrib
    return text in a.get("text", "") or text in a.get("content-desc", "")


def bounds(node):
    m = BOUND.fullmatch(node.attrib.get("bounds", ""))
    if not m:
        return None
    p = tuple(map(int, m.groups()))
    return p if p[2] > p[0] and p[3] > p[1] else None


def find(nodes, *labels, contains=False, resource=None, pred=None):
    for n in nodes:
        if not bounds(n) or n.attrib.get("enabled") == "false":
            continue
        if any((hastext if contains else label)(n, s) for s in labels):
            return n
        if resource and n.attrib.get("resource-id", "").endswith(resource):
            return n
        if pred and pred(n):
            return n
    return None


def png_chunk(tag, payload):
    return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", zlib.crc32(tag + payload))


def crop_raw_png(raw, box):
    """Save only the visible receipt/banner, never the password field or the rest of the form."""
    require(len(raw) > 16, "no-screenshot-frame")
    w, h, fmt = struct.unpack_from("<III", raw)
    channels = {1: 4, 2: 4, 3: 3, 5: 4}.get(fmt)
    require(channels is not None and 0 < w <= 1440 and 0 < h <= 2400, "screenshot-format")
    start = len(raw) - w*h*channels
    require(start in (12, 16), "screenshot-header")
    l, t, r, b = box
    l, t, r, b = max(0, l), max(0, t), min(w, r), min(h, b)
    require(r > l and b > t, "empty-screenshot-crop")
    scan = bytearray()
    for y in range(t, b):
        scan.append(0)
        row = raw[start+(y*w+l)*channels:start+(y*w+r)*channels]
        if channels == 3:
            scan.extend(row)
        else:
            for i in range(0, len(row), 4):
                scan.extend(row[i:i+3] if fmt != 5 else row[i:i+3][::-1])
    head = struct.pack(">IIBBBBB", r-l, b-t, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + png_chunk(b"IHDR", head) + png_chunk(b"IDAT", zlib.compress(scan)) + png_chunk(b"IEND", b"")


class Device:
    def __init__(self, args, output):
        self.args = args
        self.output = output
        self.xml_path = f"/data/local/tmp/aah23-ui-{uuid.uuid4().hex}.xml"
        self.dim = (480, 960)
        self.stage = "prepare"
        self.serial = args.serial
        self.fixture = Path(__file__).with_name("project")
        self.fixture_hashes = {}

    def locked_project(self):
        entries = list(self.fixture.rglob("*"))
        require(not any(f.is_symlink() for f in entries), "unexpected-linked-project-input")
        actual={f.relative_to(self.fixture).as_posix():sha(f) for f in entries if f.is_file()}
        require(set(actual)==set(PROJECT_FILES),"unexpected-host-project-input")
        try:
            locked = dict((name,digest) for digest,name in
                          (line.split("  ",1) for line in Path(__file__).with_name("project.sha256").read_text().splitlines()))
        except (OSError,ValueError) as e:
            raise GateError("synthetic-project-lock-unreadable") from e
        require(locked==actual and all(HEX.fullmatch(digest) for digest in locked.values()),"synthetic-project-lock-mismatch")
        self.fixture_hashes=locked

    def adb(self, *cmd, timeout=30, ok=True):
        try:
            p = subprocess.run(["adb", "-s", self.serial, *cmd], stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, timeout=timeout, check=False)
        except (OSError, subprocess.TimeoutExpired) as e:
            if not ok:
                return None
            raise GateError("adb-command-unavailable") from e
        if ok:
            require(p.returncode == 0, "adb-command-failed")
        return p

    def shell(self, *cmd, **options):
        return self.adb("shell", *cmd, **options)

    def nodes(self, pkg=None):
        report = self.shell("uiautomator", "dump", self.xml_path, timeout=13, ok=False)
        if report is None or report.returncode:
            return []
        data = self.adb("exec-out", "cat", self.xml_path, timeout=7, ok=False)
        if data is None or data.returncode or len(data.stdout) > 1_000_000:
            return []
        try:
            found=[]
            def collect(n, blocked=False):
                blocked = blocked or (n.attrib.get("clickable")=="true" and n.attrib.get("enabled")=="false")
                if n.tag=="node" and (pkg is None or n.attrib.get("package")==pkg):
                    if blocked:
                        n.set("enabled","false")
                    found.append(n)
                for child in n:
                    collect(child,blocked)
            collect(ET.fromstring(data.stdout))
            return found
        except ET.ParseError:
            return []

    def until(self, check, reason, seconds=72):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            value = check()
            if value is not None and value is not False:
                return value
            time.sleep(.33)
        raise GateError(reason)

    def seen(self, pkg, *labels, seconds=72, contains=False, resource=None, pred=None):
        return self.until(lambda: find(self.nodes(pkg), *labels, contains=contains, resource=resource, pred=pred),
                          "missing-control-" + self.stage, seconds)

    def tap(self, hit, touch_ms=0):
        l,t,r,b = bounds(hit)
        x,y = (l+r)//2,(t+b)//2
        require(0 <= x < self.dim[0] and 0 <= y < self.dim[1], "control-outside-test-screen")
        if touch_ms:
            self.shell("input", "touchscreen", "swipe", str(x), str(y), str(x), str(y), str(touch_ms))
        else:
            self.shell("input", "tap", str(x), str(y))

    def click(self, pkg, *labels, **kwargs):
        hit = self.seen(pkg, *labels, **kwargs)
        self.tap(hit)
        return hit

    def key(self, *codes):
        self.shell("input", "keyevent", *codes)

    def input(self, value):
        require(bool(re.fullmatch(r"[\w. -]{1,96}", value, flags=re.ASCII)), "unsafe-test-input")
        self.shell("input", "text", shlex.quote(value.replace(" ", "%s")))

    def ime_dismiss(self):
        p = self.shell("dumpsys", "input_method", ok=False, timeout=10)
        if p and b"mInputShown=true" in p.stdout:
            self.key("KEYCODE_BACK")
            time.sleep(.35)

    def clear_input(self):
        self.key("KEYCODE_MOVE_END")
        self.key(*(["KEYCODE_DEL"] * 54))

    def shot(self, kind, crop=None):
        require(kind in SHOTS, "unapproved-evidence-name")
        if crop:
            data = crop_raw_png(self.adb("exec-out", "screencap", timeout=15).stdout, crop)
        else:
            data = self.adb("exec-out", "screencap", "-p", timeout=15).stdout
        require(data.startswith(b"\x89PNG\r\n\x1a\n") and len(data) <= 3_000_000, "invalid-png")
        self.output.joinpath(kind+".png").write_bytes(data)

    def native_row_is_visibly_focused(self, row):
        # API30's DocumentsUI sometimes marks its RecyclerView focused rather than the item.
        # Compare the exact item row's pale-blue keyboard highlight to the white adjacent bands;
        # the native XML has already proven that this is the only row and has the exact filename.
        raw = self.adb("exec-out","screencap",timeout=15).stdout
        if len(raw)<16:
            return False
        width,height,fmt = struct.unpack_from("<III",raw)
        channels={1:4,2:4,3:3,5:4}.get(fmt)
        if not channels or (width,height)!=self.dim:
            return False
        start=len(raw)-width*height*channels
        if start not in (12,16):
            return False
        l,t,r,b=bounds(row)
        if r-l<190 or b-t<40 or t<130 or b+8>=height:
            return False
        def blue(x,y):
            idx=start+(y*width+x)*channels
            rgb=raw[idx:idx+3]
            red,green,blue=(rgb[::-1] if fmt==5 else rgb)
            return red>=165 and green-red>=3 and blue-red>=9
        inside=[blue(x,y) for x in (l+6,l+17,r-13) for y in (t+12,(t+b)//2,b-12)]
        outside=[blue(x,y) for x in (l+6,l+17,r-13) for y in (t-6,b+6)]
        return sum(inside)>=7 and sum(outside)<=1

    def verify_emulator(self):
        self.locked_project()
        prop = lambda name: self.shell("getprop",name).stdout.decode("utf-8", "replace").strip()
        require(self.serial.startswith("emulator-") and
                any(prop(x) == "1" for x in ("ro.kernel.qemu","ro.boot.qemu")), "not-a-disposable-emulator")
        require(prop("ro.build.version.sdk")=="30" and prop("ro.product.cpu.abi")=="x86_64", "wrong-android-profile")
        require(prop("sys.boot_completed")=="1", "device-not-booted")
        locale = prop("persist.sys.locale") or prop("ro.product.locale")
        require(locale.replace("_","-")=="en-US", "wrong-device-locale")
        display = self.shell("wm","size").stdout.decode("ascii","replace")
        wh = re.findall(r"(\d+)x(\d+)",display)
        require(wh and tuple(map(int, wh[-1]))==self.dim, "wrong-screenshot-resolution")
        require(self.shell("run-as", APP, "id", ok=False).returncode==0, "not-the-debug-test-app")
        for name in (JKS, P12):
            require(self.shell("test","-s","/sdcard/Download/"+name,ok=False).returncode==0, "synthetic-signing-file-missing")
        require(self.shell("test","!","-e",DEST,ok=False).returncode==0, "project-folder-already-exists")
        self.not_installed()
        require(not self.archives(), "runner-library-is-not-empty")

    def not_installed(self):
        p = self.shell("pm","list","packages","--user","0",PACKAGE,ok=False,timeout=16)
        require(p is not None and p.returncode==0 and not p.stdout.strip() and not p.stderr.strip(),
                "fixture-apk-installed-or-unverifiable")

    def use_internal(self):
        self.click(DOCS,"Show roots","Open navigation drawer",resource="/toolbar_nav_button")
        self.click(DOCS, "Android SDK built for x86_64", "Internal storage", "sdk_gphone_x86_64",
                   pred=lambda n:"x86_64" in n.attrib.get("text","") and bounds(n)[0] < 98)
        time.sleep(.3)

    def select_keystore(self, name):
        self.click(APP,"选择 keystore 文件","重新选择文件")
        self.use_internal()
        menu = find(self.nodes(DOCS),"List view",resource="/mode_icon")
        if menu is not None and label(menu,"List view"):
            self.tap(menu)
        self.click(DOCS,"Search",resource="/option_menu_search")
        field = self.seen(DOCS, resource="/search_src_text",
                          pred=lambda n:n.attrib.get("class")=="android.widget.EditText")
        self.tap(field)
        self.input(name.rsplit(".",1)[0])
        self.key("KEYCODE_ENTER")
        def target():
            nodes=self.nodes(DOCS)
            rows=[n for n in nodes if n.attrib.get("resource-id","").endswith("/item_root")
                  and bounds(n) and n.attrib.get("enabled")=="true"]
            # The native search must show one document row, uniquely named, not a root/extension match.
            if len(rows)!=1:
                return None
            row=rows[0]
            exact=[n for n in row.iter("node") if label(n,name) and bounds(n)]
            return (row,exact[0]) if len(exact)==1 else None

        def selected():
            return find(self.nodes(APP),"已选择："+name,contains=True)

        self.until(target,"native-search-must-show-one-exact-synthetic-document",seconds=72)
        self.ime_dismiss()
        _,hit=self.until(target,"native-exact-document-lost-after-keyboard-dismiss",seconds=25)
        self.tap(hit)
        # Some stock API30 RecyclerViews visibly respond to touch but don't open the row.
        # Never use Enter/Center unless the sole exact match is also the native focused row.
        end=time.monotonic()+7
        while time.monotonic()<end:
            if selected() is not None:
                return
        self.ime_dismiss()
        moved=False
        for _ in range(6):
            row,hit=self.until(target,"native-exact-search-result-missing-for-keyboard",seconds=22)
            focused=any(n.attrib.get("focused")=="true" for n in row.iter("node"))
            if bounds(hit)[1]>100 and (focused or moved and self.native_row_is_visibly_focused(row)):
                self.key("KEYCODE_DPAD_CENTER")
                self.until(selected,"documentsui-did-not-return-the-focused-exact-synthetic-file",seconds=35)
                return
            self.key("KEYCODE_DPAD_DOWN")
            moved=True
        raise GateError("exact-synthetic-document-never-focused")

    def fill_and_import(self):
        password = self.seen(APP,"PKCS12 密码",pred=lambda n:n.attrib.get("password")=="true" and
                             n.attrib.get("class")=="android.widget.EditText")
        self.tap(password)
        self.input(self.args.fixture_password)
        self.ime_dismiss()
        direct = self.nodes(APP)
        if not find(direct,ALIAS):
            alias = self.seen(APP,"别名",pred=lambda n:n.attrib.get("class")=="android.widget.EditText" and
                              n.attrib.get("password")!="true")
            self.tap(alias)
            self.clear_input()
            self.input(ALIAS)
            self.ime_dismiss()
        self.click(APP,"导入并保存")

    def signing_import(self, case_callback):
        self.shell("am","start","-W","-n",APP+"/.MainActivity",timeout=90)
        self.stage="signing-settings"
        self.click(APP,"设置")
        self.click(APP,"签名密钥")
        self.seen(APP,"尚未导入自有密钥","选择 keystore 文件")
        self.stage=CASES[0]
        self.select_keystore(JKS)
        self.fill_and_import()
        denied = self.seen(APP,"不支持 JKS",contains=True)
        require(find(self.nodes(APP),"已导入自有签名密钥") is None,"jks-must-not-be-imported")
        x,y,r,b = bounds(denied)
        self.shot("jks-refused",(max(0,x-5),y,max(r,x+1),b))
        case_callback(CASES[0])
        self.stage=CASES[1]
        self.select_keystore(P12)
        self.fill_and_import()
        def ready():
            n = self.nodes(APP)
            head = find(n,"已导入自有签名密钥")
            alias = find(n,"别名："+ALIAS)
            cert = find(n,pred=lambda q:self.args.expected_cert in normcert(q.attrib.get("text","")))
            return (head,alias,cert) if head is not None and alias is not None and cert is not None else None
        heading, alias, cert = self.until(ready,"pkcs12-alias-or-certificate-not-visible")
        top=min(bounds(w)[1] for w in (heading,alias,cert))
        bottom=max(bounds(w)[3] for w in (heading,alias,cert))
        self.shot("p12-imported",(0,top,self.dim[0],bottom))
        case_callback(CASES[1])
        self.click(APP,"关闭")
        self.seen(APP,"设置")
        self.click(APP,"关闭")

    def project_tab(self):
        self.click(APP,pred=lambda n:label(n,"工程") and bounds(n)[1]>self.dim[1]*.76)
        self.seen(APP,"打开工程","更换工程","构建 APK","工程文件")

    def real_saf_grant(self):
        self.stage="native-saf-project"
        self.project_tab()
        self.click(APP,"打开工程","更换工程",contains=False)
        n = self.nodes(DOCS)
        # CREATE NEW FOLDER in the blocked storage root is a known stock API30 screen.
        # Do not create a same-named child of Download or another remembered picker location.
        if find(n,"CREATE NEW FOLDER") is None:
            root_crumb = find(n,pred=lambda a:bounds(a)[1] in range(100,145) and
                              any(word in a.attrib.get("text","").lower()
                                  for word in ("x86_64","internal storage")))
            if root_crumb is not None:
                self.tap(root_crumb)
            else:
                self.use_internal()
        self.click(DOCS,"CREATE NEW FOLDER")
        field = self.seen(DOCS,pred=lambda n:n.attrib.get("class")=="android.widget.EditText")
        self.tap(field)
        self.clear_input()
        self.input(PROJECT)
        self.click(DOCS,"OK","Create","CREATE")
        self.seen(DOCS,PROJECT)
        self.seen(DOCS,"USE THIS FOLDER","Use this folder")
        require(self.shell("test","-d",DEST,ok=False).returncode==0,"native-project-folder-not-created-at-expected-root")
        self.adb("push",str(self.fixture)+"/.",DEST+"/",timeout=120)
        got=self.shell("sha256sum",*(f"{DEST}/{name}" for name in PROJECT_FILES)).stdout
        observed={}
        for line in got.decode("ascii","replace").splitlines():
            pair=line.split(maxsplit=1)
            if len(pair)==2 and pair[1].startswith(DEST+"/"):
                observed[pair[1][len(DEST)+1:]]=pair[0]
        require(observed==self.fixture_hashes,"synthetic-project-content-mismatch")
        self.click(DOCS,"USE THIS FOLDER","Use this folder")
        confirm = self.until(lambda:(lambda n:n if find(n,"Allow","ALLOW") is not None
                              and find(n,PROJECT,contains=True) is not None else None)(self.nodes()),
                             "native-folder-permission-confirmation-missing")
        self.shot("saf-confirmation")
        self.tap(find(confirm,"Allow","ALLOW"))
        self.seen(APP,PROJECT,contains=True)
        self.project_tab()
        self.seen(APP,"构建 APK")

    def archives(self):
        p=self.shell("run-as",APP,"ls","-1","files/library",ok=False,timeout=20)
        require(p is not None,"archive-index-unavailable")
        if p.returncode!=0:
            require(b"No such file or directory" in p.stdout+p.stderr,"archive-index-unavailable")
            return set()
        return {s for s in p.stdout.decode("ascii","replace").splitlines() if UUID.fullmatch(s)}

    def wait_archive(self, before):
        def new():
            found=self.archives()
            require(before.issubset(found) and len(found-before)<=1,"unexpected-version-count")
            return next(iter(found-before),None)
        return self.until(new,"no-confirmed-archive-after-build",seconds=self.args.build_timeout)

    def inspect_archive(self, version_id, flavor):
        require(UUID.fullmatch(version_id),"unsafe-version-id")
        raw=self.adb("exec-out","run-as",APP,"cat",f"files/library/{version_id}/version.json",timeout=20).stdout
        require(0 < len(raw)<=1_000_000,"bad-version-metadata-length")
        try:
            version=json.loads(raw)
        except (ValueError,UnicodeError) as e:
            raise GateError("invalid-version-json") from e
        name=f"{PACKAGE}-{flavor}.apk"
        require(version.get("id")==version_id and version.get("name")==PROJECT and version.get("packageName")==PACKAGE,
                "version-identity-wrong")
        uri=urllib.parse.urlparse(version.get("project",""))
        require(uri.scheme=="content" and uri.netloc==PROVIDER and urllib.parse.unquote(uri.path)==f"/tree/primary:{PROJECT}",
                "version-does-not-belong-to-actual-saf-grant")
        hashes=version.get("files") or {}
        cert=version.get("certificate","").lower()
        require(set(hashes)=={name} and HEX.fullmatch(hashes[name]) and HEX.fullmatch(cert),"named-apk-or-hash-missing")
        source=version.get("source") or {}
        require(all(k in source for k in PROJECT_FILES if k.endswith("/Counter.kt") or k.endswith("/CounterTest.kt")),
                "archive-does-not-bind-kotlin-project")
        tests=version.get("tests","")
        require(bool(re.search(r"(?i)(?:OK\s*\(\s*1\s+tests?\s*\)|Tests run:\s*1\s*,\s*Failures:\s*0)",tests)),
                "no-1-tested-kotlin-receipt")
        # Never copy APKs into the output directory or retain them after identity checks.
        container=hashlib.sha256(name.encode("utf-8")).hexdigest()+".apk"
        with tempfile.TemporaryDirectory(prefix="aah23-apk-readback-") as tmp:
            dest=Path(tmp)/"readback.apk"
            with dest.open("wb") as fd:
                p=subprocess.run(["adb","-s",self.serial,"exec-out","run-as",APP,"cat",
                                  f"files/library/{version_id}/files/{container}"],stdout=fd,stderr=subprocess.DEVNULL,timeout=100)
            require(p.returncode==0 and dest.stat().st_size>0 and sha(dest)==hashes[name],"archived-apk-sha-mismatch")
            p=subprocess.run([str(self.args.apksigner),"verify","--print-certs",str(dest)],stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL,timeout=100)
            signers=re.findall(rb"Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]{64})",p.stdout)
            require(p.returncode==0 and [d.decode().lower() for d in signers]==[cert],"android-apk-certificate-mismatch")
            with zipfile.ZipFile(dest) as apk:
                dexes=[i for i in apk.infolist() if re.fullmatch(r"classes(?:\d+)?\.dex",i.filename)]
                require(any(b"Ldev/aah/fixture/releasegate/CounterKt;" in apk.read(i) for i in dexes if i.file_size<24_000_000),
                        "compiled-fixture-kotlin-class-missing")
        signed = flavor=="signed"
        require((cert==self.args.expected_cert)==signed, "explicit-and-debug-signing-identities-not-separated")
        return {"archive_id":version_id,"archive_name":name,"apk_sha256":hashes[name],
                "certificate_sha256":cert,"tests_run":1,"tests_failed":0}

    def check_prompt(self):
        def proof():
            n=self.nodes(APP)
            h=find(n,APPROVAL)
            deny=find(n,"拒绝")
            allow=find(n,"允许")
            required=[f"工程：{PROJECT}",PROVIDER,f"primary:{PROJECT}",f"应用包名：{PACKAGE}",f"签名别名：{ALIAS}"]
            got=all(find(n,w,contains=True) is not None for w in required)
            cert=find(n,pred=lambda x:self.args.expected_cert in normcert(x.attrib.get("text","")))
            return (deny,allow) if h is not None and got and cert is not None and deny is not None and allow is not None else None
        return self.until(proof,"incomplete-real-signing-approval",seconds=150)

    def archive_screen(self, kind):
        # Capture a non-sensitive app build/works screen only after byte and signer verification.
        self.seen(APP,"已归档","已构建","安装 APK","已生成","已完成",contains=True)
        self.shot(kind)

    def execute(self, out, case_callback):
        self.verify_emulator()
        self.signing_import(case_callback)
        self.real_saf_grant()
        self.stage=CASES[2]
        self.click(APP,"构建 APK")
        debug_id=self.wait_archive(set())
        out["debug"]=self.inspect_archive(debug_id,"debug")
        self.not_installed()
        self.archive_screen("debug-archive")
        case_callback(CASES[2])
        self.stage=CASES[3]
        before={debug_id}
        self.project_tab()
        self.click(APP,"构建签名 APK")
        deny,_=self.check_prompt()
        self.shot("signing-confirmation")
        self.tap(deny)
        def closed():
            n=self.nodes(APP)
            return bool(n) and find(n,APPROVAL) is None
        self.until(closed,"refusal-did-not-close-own-signing-approval")
        self.seen(APP,"用户拒绝了本次操作",contains=True)
        time.sleep(5)
        require(self.archives()==before,"denied-signing-created-an-archive")
        self.not_installed()
        self.shot("signing-rejected")
        self.project_tab()
        self.click(APP,"构建签名 APK")
        _,allow=self.check_prompt()
        self.tap(allow)
        signed_id=self.wait_archive(before)
        out["signed"]=self.inspect_archive(signed_id,"signed")
        require(out["signed"]["apk_sha256"]!=out["debug"]["apk_sha256"],"duplicate-apk-digest")
        require(self.archives()=={debug_id,signed_id},"unexpected-final-archive-count")
        self.not_installed()
        self.archive_screen("signed-archive")
        self.stage="cold-reopen-and-archive-readback"
        self.shell("am","force-stop",APP)
        self.shell("am","start","-W","-n",APP+"/.MainActivity",timeout=90)
        self.seen(APP,"设置","工程","连接模型","任务")
        time.sleep(3)
        require(self.archives()=={debug_id,signed_id},"archive-count-changed-on-cold-reopen")
        require(self.inspect_archive(debug_id,"debug")==out["debug"],"debug-archive-changed-on-cold-reopen")
        require(self.inspect_archive(signed_id,"signed")==out["signed"],"signed-archive-changed-on-cold-reopen")
        self.not_installed()
        out["not_installed"]=True
        out["persisted_after_restart"]=True
        out["cold_reopen"]={"status":"PASS","same_version_ids":True,"same_apk_sha256":True,
                            "same_certificate_sha256":True,"not_installed":True}
        case_callback(CASES[3])


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--serial",required=True)
    parser.add_argument("--apksigner",required=True,type=Path)
    parser.add_argument("--expected-cert",required=True,type=normcert)
    parser.add_argument("--fixture-password",required=True)
    parser.add_argument("--evidence",required=True,type=Path)
    parser.add_argument("--build-timeout",type=int,default=480)
    args=parser.parse_args()
    require(re.fullmatch(r"emulator-\d{4,6}",args.serial),"unsafe-serial")
    require(HEX.fullmatch(args.expected_cert) and args.apksigner.is_file(),"invalid-test-identity")
    require(60<=args.build_timeout<=900 and re.fullmatch(r"[a-zA-Z0-9_-]{8,64}",args.fixture_password),"invalid-fixture-config")
    output=args.evidence.resolve()
    output.mkdir(mode=0o700,parents=True,exist_ok=True)
    require(not (output/"device-result.json").exists(),"evidence-directory-reused")
    report={"status":"FAIL","tests":[{"name":name,"status":"FAIL"} for name in CASES]}
    def passed(name):
        next(row for row in report["tests"] if row["name"]==name)["status"]="PASS"
        print("PASS",name,flush=True)
    device=Device(args,output)
    try:
        device.execute(report,passed)
        require(all(row["status"]=="PASS" for row in report["tests"]),"device-tests-incomplete")
        report["status"]="PASS"
    except GateError as problem:
        report["error"]={"stage":device.stage,"code":str(problem)}
        print("FAIL",device.stage,str(problem),flush=True)
    except Exception as problem:
        report["error"]={"stage":device.stage,"code":type(problem).__name__}
        print("FAIL",device.stage,type(problem).__name__,flush=True)
    finally:
        device.shell("rm","-f",device.xml_path,ok=False,timeout=6)
        tmp=output/".device-result.pending"
        tmp.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
        os.replace(tmp,output/"device-result.json")
    return 0 if report["status"]=="PASS" else 1


if __name__=="__main__":
    raise SystemExit(main())
