#!/usr/bin/env python3
"""Build a signed preview for a single USB device. Keep its version across tools."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent
VERSION = ROOT / 'version.properties'
APK = ROOT / 'app/build/outputs/apk/release'
ADB = ['adb','-d']


def device():
    dump = subprocess.check_output(ADB+['shell','dumpsys','package','com.loez.cliprelay'], text=True)
    name = re.search(r'\bversionName=(\S+)',dump)
    code = re.search(r'\bversionCode=(\d+)',dump)
    if not name or not code:
        raise SystemExit('请连接一台已安装剪贴桥的 USB 手机')
    return name[1], int(code[1])


def plan(base, beta, code, phone, installed):
    match = re.fullmatch(r'(\d+\.\d+\.\d+)(?:-beta\.(\d+))?',phone)
    if not match:
        raise SystemExit('无法识别手机版本')
    if tuple(map(int,match[1].split('.'))) > tuple(map(int,base.split('.'))) or (match[1]==base and not match[2]):
        raise SystemExit('请先将 base 提升到下一个未发布版本')
    if match[1]==base:
        beta = max(beta, int(match[2])+1)
    return max(1,beta), max(code,installed+1)


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--plan',action='store_true')
    parser.add_argument('--built',action='store_true',help='Install an already assembled, matching signed preview')
    args=parser.parse_args()
    with (ROOT/'build.gradle.kts').open('r') as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        values=dict(line.split('=',1) for line in VERSION.read_text().splitlines() if line)
        base=values['base']
        beta,code=plan(base,int(values['beta']),int(values['code']),*device())
        name=f'{base}-beta.{beta}'
        print(f'{name} ({code})',flush=True)
        if args.plan:
            return
        if not args.built:
            env=os.environ.copy()
            env.setdefault('JAVA_HOME','/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home')
            if not env.get('CLIPRELAY_SIGNING_STORE'):
                env['CLIPRELAY_SIGNING_STORE']=str(Path.home()/'.config/cliprelay-signing/release.p12')
                env['CLIPRELAY_KEY_ALIAS']='cliprelay'
                password=subprocess.check_output(['security','find-generic-password','-s','com.loez.cliprelay.android.release','-w'],text=True).strip()
                env['CLIPRELAY_STORE_PASSWORD']=env['CLIPRELAY_KEY_PASSWORD']=password
            subprocess.run(['./gradlew',f'-PclipBeta={beta}',f'-PclipCode={code}',':app:testDebugUnitTest',':app:assembleRelease'],cwd=ROOT,env=env,check=True)
        metadata=json.loads((APK/'output-metadata.json').read_text())
        item=metadata['elements'][0]
        if (item['versionName'],item['versionCode'])!=(name,code) or item['outputFile']!='app-release.apk':
            raise SystemExit('版本不匹配，未安装')
        subprocess.run(ADB+['install','-r','--user','0',str(APK/'app-release.apk')],check=True)
        if device()!=(name,code):
            raise SystemExit('手机版本核对失败')
        tmp=VERSION.with_suffix('.tmp')
        tmp.write_text(f'base={base}\nbeta={beta}\ncode={code}\n')
        tmp.replace(VERSION)
        print('已核对手机版本。更新后请恢复此前启用的 USB 增强和网络诊断。')


if __name__=='__main__':
    main()
