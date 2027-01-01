"""KeyFerry 局域网 OTA（方案：WiFi HTTP，全程不碰蓝牙、不插拔、不按键）。

原理：设备开机常连局域网并常开 /api/ota（带 X-KF-Flash 头校验）。
      本脚本自动扫描所在 /24 网段，用「向 /api/ota POST 空体 → 返回 400 bad size」识别 KeyFerry，
      再直接 POST 固件（绕过系统代理），设备写完自动重启。

用法：
  python kf_flash_lan.py                 # 自动发现 + 刷 firmware/prebuilt/keyferry.bin
  python kf_flash_lan.py --ip <device-ip> --fw path.bin
"""
import sys, time, argparse, urllib.request, urllib.error, socket, ipaddress
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HDRS = {"X-KF-Flash": "keyferry-ota"}
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))  # 绕过系统代理
DEFAULT_FW = Path(__file__).resolve().parent.parent / "firmware" / "prebuilt" / "keyferry.bin"


def _get(path, ip, data=None, headers=None, timeout=1.0):
    url = f"http://{ip}{path}"
    req = urllib.request.Request(url, data=data, method=("POST" if data is not None else "GET"),
                                 headers=headers or {})
    return OPENER.open(req, timeout=timeout)


def probe(ip):
    """识别 KeyFerry：向 /api/ota 发空体，正确设备返回 400 且体含 'bad size'。"""
    try:
        with _get("/api/ota", ip, data=b"", headers=dict(HDRS, **{"Content-Type": "application/octet-stream"}), timeout=0.6) as r:
            return None
    except urllib.error.HTTPError as e:
        try:
            body = e.read(64).decode("utf-8", "replace")
        except Exception:
            body = ""
        if e.code == 400 and "bad size" in body:
            return ip
    except Exception:
        return None
    return None


def local_subnet():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
    except Exception:
        ip = "127.0.0.1"
    finally:
        s.close()
    net = ipaddress.ip_network(ip + "/24", strict=False)
    return ip, net


def discover(timeout=20):
    me, net = local_subnet()
    print(f"本机 {me}，扫描 {net} ...")
    hosts = [str(h) for h in net.hosts() if str(h) != me]
    t0 = time.time()
    found = []
    with ThreadPoolExecutor(max_workers=64) as ex:
        for r in ex.map(probe, hosts):
            if r:
                found.append(r)
                print("  发现 KeyFerry:", r)
                break
    print(f"扫描完成 {time.time()-t0:.1f}s")
    return found[0] if found else None


def upload(ip, fw: Path):
    data = fw.read_bytes()
    print(f"上传 {fw.name} {len(data)} 字节 → http://{ip}/api/ota")
    hdr = dict(HDRS, **{"Content-Type": "application/octet-stream", "Content-Length": str(len(data))})
    t0 = time.time()
    try:
        with _get("/api/ota", ip, data=data, headers=hdr, timeout=180) as r:
            print("HTTP", r.status, r.read()[:120], f"{time.time()-t0:.1f}s")
            return True
    except urllib.error.HTTPError as e:
        print("HTTPError", e.code, e.reason, f"{time.time()-t0:.1f}s"); return e.code == 200
    except Exception as e:
        print("EXC", type(e).__name__, f"{time.time()-t0:.1f}s（写完自动重启会断开，属正常）"); return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ip"); ap.add_argument("--fw", default=str(DEFAULT_FW))
    args = ap.parse_args()
    fw = Path(args.fw)
    if not fw.exists():
        print("找不到固件:", fw); return 2
    ip = args.ip or discover()
    if not ip:
        print("网段内没找到 KeyFerry（确认设备已连同一局域网、wifi_en=1）"); return 1
    ok = upload(ip, fw)
    print("完成。" if ok else "失败。")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
