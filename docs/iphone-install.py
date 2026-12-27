#!/usr/bin/env python3
"""
W-music Installer for iPhone (a-Shell / a-Shell mini) & Python 3.
Zero external dependencies: pure-Python RSA-2048 + streaming Wi-Fi ADB.
"""
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import ipaddress
import json
import math
import os
import secrets
import socket
import struct
import sys
import time
import urllib.parse
import urllib.request
import zipfile

DEFAULT_APK_URLS = [
    "https://github.com/ortailss/w-music/releases/latest/download/W-music.apk",
]
ALLOWED_PUBLIC_HOSTS = {
    "github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
}
EXPECTED_CERT_SHA256 = "b77b76743135991a6ab9c9980e1bc5b925089f0016d2532675b927784055444e"
PKG = "ru.wmusic.watch"
MAX_APK_BYTES = 25 * 1024 * 1024
MAX_PACKET_SIZE = 4 * 1024 * 1024
MAX_HANDSHAKE_PACKETS = 16

CMD_CNXN = 0x4E584E43
CMD_AUTH = 0x48545541
CMD_OPEN = 0x4E45504F
CMD_OKAY = 0x59414B4F
CMD_CLSE = 0x45534C43
CMD_WRTE = 0x45545257
CMD_STLS = 0x534C5453
SHA1_PREFIX = bytes.fromhex("3021300906052b0e03021a05000414")


def _is_probable_prime(n: int) -> bool:
    if n < 2:
        return False
    for p in (3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37, 41, 43, 47, 53, 59, 61, 67, 71, 73, 79, 83, 89, 97):
        if n == p:
            return True
        if n % p == 0:
            return False
    d, r = n - 1, 0
    while (d & 1) == 0:
        d >>= 1
        r += 1
    for _ in range(16):
        a = secrets.randbelow(n - 3) + 2
        x = pow(a, d, n)
        if x == 1 or x == n - 1:
            continue
        for _ in range(r - 1):
            x = pow(x, 2, n)
            if x == n - 1:
                break
        else:
            return False
    return True


def _gen_prime(bits: int) -> int:
    while True:
        cand = secrets.randbits(bits) | (1 << (bits - 1)) | 1
        if _is_probable_prime(cand):
            return cand


def _gen_rsa_2048() -> dict:
    try:
        from cryptography.hazmat.primitives.asymmetric import rsa
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        pub = key.public_key().public_numbers()
        priv = key.private_numbers()
        return {"n": pub.n, "e": pub.e, "d": priv.d}
    except Exception:
        pass
    print("Генерация RSA-2048 ключа (один раз, займёт пару секунд)...")
    e = 65537
    while True:
        p, q = _gen_prime(1024), _gen_prime(1024)
        if p == q:
            continue
        n = p * q
        if n.bit_length() != 2048:
            continue
        phi = (p - 1) * (q - 1)
        if math.gcd(e, phi) == 1:
            return {"n": n, "e": e, "d": pow(e, -1, phi)}


def load_or_create_rsa_key() -> dict:
    # On iOS a-Shell, ~ (app container root) is read-only; ~/Documents and cwd are writable.
    candidates = [
        os.path.expanduser("~/Documents/.m_wallet_adbkey.json"),
        os.path.expanduser("~/Documents/.wmusic_adbkey.json"),
        os.path.abspath(".wmusic_adbkey.json"),
    ]
    for key_path in candidates:
        try:
            if os.path.exists(key_path):
                with open(key_path, "r", encoding="utf-8") as f:
                    data = json.load(f)
                if all(k in data for k in ("n", "e", "d")) and int(data["n"]).bit_length() == 2048:
                    return {"n": int(data["n"]), "e": int(data["e"]), "d": int(data["d"])}
        except Exception:
            pass
    key = _gen_rsa_2048()
    for key_path in candidates[1:]:
        try:
            parent = os.path.dirname(key_path)
            if parent and not os.path.isdir(parent):
                continue
            fd = os.open(key_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                json.dump(key, f)
            break
        except OSError:
            continue
    return key


def sign_adb_token(key: dict, token: bytes) -> bytes:
    n, d = key["n"], key["d"]
    k = (n.bit_length() + 7) // 8
    t = SHA1_PREFIX + token
    ps_len = k - len(t) - 3
    em = b"\x00\x01" + (b"\xff" * ps_len) + b"\x00" + t
    return pow(int.from_bytes(em, "big"), d, n).to_bytes(k, "big")


def encode_adb_pubkey(key: dict) -> bytes:
    n, e = key["n"], key["e"]
    words = 64
    r32 = 1 << 32
    n0inv = (r32 - pow(n % r32, -1, r32)) & 0xFFFFFFFF
    rr = ((1 << 2048) ** 2) % n

    def to_words(v):
        out = bytearray()
        for _ in range(words):
            out += struct.pack("<I", v & 0xFFFFFFFF)
            v >>= 32
        return bytes(out)

    raw = struct.pack("<II", words, n0inv) + to_words(n) + to_words(rr) + struct.pack("<I", e)
    return base64.b64encode(raw) + b" wmusic-installer@iphone\x00"


def parse_target(raw: str):
    addr = raw.strip()
    if ":" in addr:
        host, pstr = addr.rsplit(":", 1)
        port = int(pstr.strip())
    else:
        host, port = addr, 5555
    if not (1 <= port <= 65535):
        raise ValueError("Некорректный порт ADB (1..65535)")
    ip = ipaddress.IPv4Address(host.strip())
    if (not ip.is_private) or ip.is_unspecified or ip.is_loopback or ip.is_multicast or ip.is_reserved:
        raise ValueError("Разрешены только локальные IP (192.168.x.x / 10.x.x.x / 172.16-31.x.x)")
    return str(ip), port


class ADB:
    def __init__(self, addr: str):
        host, port = parse_target(addr)
        self.key = load_or_create_rsa_key()
        self.sock = socket.create_connection((host, port), timeout=12)
        self.max_data = 65536
        self.next_id = 1
        self._handshake()

    def _write(self, cmd, arg0, arg1, data=b""):
        csum = sum(data) & 0xFFFFFFFF
        hdr = struct.pack("<6I", cmd, arg0, arg1, len(data), csum, cmd ^ 0xFFFFFFFF)
        self.sock.sendall(hdr + data)

    def _read_exact(self, n):
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise EOFError("Соединение закрыто часами")
            buf += chunk
        return bytes(buf)

    def _read(self):
        cmd, arg0, arg1, dlen, _, magic = struct.unpack("<6I", self._read_exact(24))
        if magic != (cmd ^ 0xFFFFFFFF):
            raise ValueError("Повреждённый заголовок ADB")
        if dlen > MAX_PACKET_SIZE:
            raise ValueError(f"Слишком большой пакет ADB: {dlen}")
        data = self._read_exact(dlen) if dlen else b""
        return cmd, arg0, arg1, data

    def _handshake(self):
        self._write(CMD_CNXN, 0x01000000, self.max_data, b"host::\x00")
        sent_sig, sent_pub = False, False
        for _ in range(MAX_HANDSHAKE_PACKETS):
            self.sock.settimeout(90 if sent_pub else 15)
            cmd, arg0, arg1, data = self._read()
            if cmd == CMD_CNXN:
                if arg1 and arg1 < self.max_data:
                    self.max_data = arg1
                self.sock.settimeout(180)
                return
            if cmd == CMD_STLS:
                raise RuntimeError("Часы требуют ADB over TLS (Wear OS 4/5)")
            if cmd == CMD_AUTH and arg0 == 1:
                if not sent_sig:
                    sent_sig = True
                    self._write(CMD_AUTH, 2, 0, sign_adb_token(self.key, data))
                elif not sent_pub:
                    sent_pub = True
                    print(">>> Подтвердите отладку на экране часов («Всегда разрешать» → ОК)...")
                    self._write(CMD_AUTH, 3, 0, encode_adb_pubkey(self.key))
                else:
                    raise RuntimeError("Отладка отклонена на часах")
        raise RuntimeError("Слишком много пакетов при подключении к ADB")

    def _open(self, dest: str):
        lid = self.next_id
        self.next_id += 1
        self._write(CMD_OPEN, lid, 0, dest.encode() + b"\x00")
        while True:
            cmd, arg0, arg1, _ = self._read()
            if arg1 != lid:
                continue
            if cmd == CMD_OKAY:
                return lid, arg0
            if cmd == CMD_CLSE:
                raise RuntimeError(f"Поток {dest} отклонён")

    def shell(self, cmd_str: str) -> str:
        lid, rid = self._open("shell:" + cmd_str)
        out = bytearray()
        while True:
            cmd, _, arg1, data = self._read()
            if arg1 != lid:
                continue
            if cmd == CMD_WRTE:
                out += data
                self._write(CMD_OKAY, lid, rid)
            elif cmd == CMD_CLSE:
                self._write(CMD_CLSE, lid, rid)
                return out.decode("utf-8", errors="replace").strip()

    def _sync_write(self, lid, rid, payload):
        self._write(CMD_WRTE, lid, rid, payload)
        while True:
            cmd, _, arg1, data = self._read()
            if arg1 != lid:
                continue
            if cmd == CMD_OKAY:
                return
            if cmd == CMD_WRTE:
                self._write(CMD_OKAY, lid, rid)
                if data.startswith(b"FAIL"):
                    raise RuntimeError(data[8:].decode("utf-8", errors="ignore"))
            elif cmd == CMD_CLSE:
                raise RuntimeError("sync закрыт")

    def push_stream(self, remote_path: str, stream, total: int):
        lid, rid = self._open("sync:")
        spec = (remote_path + ",33188").encode()
        self._sync_write(lid, rid, b"SEND" + struct.pack("<I", len(spec)) + spec)
        csz = min(32768, max(1024, self.max_data - 8))
        sent = 0
        checked = False
        while True:
            chunk = stream.read(csz)
            if not chunk:
                break
            if not checked:
                if len(chunk) < 4 or chunk[:4] != b"PK\x03\x04":
                    raise RuntimeError("Скачанный файл не является корректным APK")
                checked = True
            sent += len(chunk)
            if sent > MAX_APK_BYTES:
                raise RuntimeError("APK слишком большой")
            self._sync_write(lid, rid, b"DATA" + struct.pack("<I", len(chunk)) + chunk)
        if not checked:
            raise RuntimeError("Пустой ответ от сервера")
        self._sync_write(lid, rid, b"DONE" + struct.pack("<I", int(time.time())))
        while True:
            cmd, _, arg1, resp = self._read()
            if arg1 != lid:
                continue
            if cmd == CMD_WRTE:
                self._write(CMD_OKAY, lid, rid)
                if resp.startswith(b"FAIL"):
                    raise RuntimeError(resp[8:].decode("utf-8", errors="ignore"))
                break
            if cmd == CMD_CLSE:
                break
        self._write(CMD_CLSE, lid, rid)
        print(f"  Передано {sent / 1024:.1f} КБ")

    def close(self):
        self.sock.close()


def _is_private_host(host: str) -> bool:
    try:
        return ipaddress.IPv4Address(host).is_private
    except Exception:
        return False


def verify_apk_cert_pin(apk_bytes: bytes, expected_hex: str) -> None:
    if len(apk_bytes) < 64 or apk_bytes[:4] != b"PK\x03\x04":
        raise RuntimeError("Скачанный файл не является корректным APK")
    try:
        with zipfile.ZipFile(io.BytesIO(apk_bytes), "r") as zf:
            if "AndroidManifest.xml" not in zf.namelist():
                raise RuntimeError("APK не содержит AndroidManifest.xml")
    except zipfile.BadZipFile:
        raise RuntimeError("Повреждённый ZIP-архив APK")
    tail_len = min(len(apk_bytes), 65557)
    tail = apk_bytes[-tail_len:]
    eocd = -1
    for i in range(tail_len - 22, -1, -1):
        if tail[i:i + 4] == b"PK\x05\x06":
            clen = struct.unpack_from("<H", tail, i + 20)[0]
            if i + 22 + clen == tail_len:
                eocd = i
                break
    if eocd < 0:
        raise RuntimeError("ZIP EOCD не найден в APK")
    cd_off = struct.unpack_from("<I", tail, eocd + 16)[0]
    if cd_off < 32 or cd_off > len(apk_bytes) or apk_bytes[cd_off - 16:cd_off] != b"APK Sig Block 42":
        raise RuntimeError("Отсутствует подпись APK v2/v3")
    block_size = struct.unpack_from("<Q", apk_bytes, cd_off - 24)[0]
    start = cd_off - block_size - 8
    if block_size < 24 or block_size > 4 * 1024 * 1024 or start < 0:
        raise RuntimeError("Некорректный блок подписи APK")
    block = apk_bytes[start:cd_off]
    if struct.unpack_from("<Q", block, 0)[0] != block_size:
        raise RuntimeError("Повреждённый блок подписи APK")

    pos, end = 8, len(block) - 24
    v2_blocks, v3_blocks = 0, 0
    while pos + 12 <= end:
        pair_len = struct.unpack_from("<Q", block, pos)[0]
        pos += 8
        if pair_len < 4 or pos + pair_len > end:
            raise RuntimeError("Повреждён блок подписи APK")
        pair_id = struct.unpack_from("<I", block, pos)[0]
        val_off, val_end = pos + 4, pos + pair_len
        pos = val_end
        if pair_id == 0x1B93AD61:
            raise RuntimeError("Неподдерживаемая схема подписи APK v3.1")
        if pair_id not in (0x7109871A, 0xF05368C0):
            continue
        if pair_id == 0x7109871A:
            v2_blocks += 1
        else:
            v3_blocks += 1
        if val_off + 4 > val_end:
            raise RuntimeError("Повреждён блок подписи APK")
        signers_len = struct.unpack_from("<I", block, val_off)[0]
        sp, s_end = val_off + 4, val_off + 4 + signers_len
        if signers_len <= 0 or s_end > val_end:
            raise RuntimeError("Пустой блок подписантов APK")
        signer_count = 0
        while sp < s_end:
            if sp + 4 > s_end:
                raise RuntimeError("Повреждён signer в APK")
            signer_len = struct.unpack_from("<I", block, sp)[0]
            sp += 4
            if signer_len < 12 or sp + signer_len > s_end:
                raise RuntimeError("Некорректный signer в APK")
            signer_end = sp + signer_len
            sd_len = struct.unpack_from("<I", block, sp)[0]
            sdp = sp + 4
            sd_end = sdp + sd_len
            if sd_len < 12 or sd_end > signer_end:
                raise RuntimeError("Некорректный signed_data в APK")
            digests_len = struct.unpack_from("<I", block, sdp)[0]
            cp = sdp + 4 + digests_len
            if cp + 4 > sd_end:
                raise RuntimeError("Некорректный блок digests в APK")
            certs_len = struct.unpack_from("<I", block, cp)[0]
            cp += 4
            c_end = cp + certs_len
            if certs_len <= 4 or c_end > sd_end or cp + 4 > c_end:
                raise RuntimeError("Отсутствуют сертификаты в APK")
            cert_len = struct.unpack_from("<I", block, cp)[0]
            cp += 4
            if cert_len <= 0 or cp + cert_len > c_end:
                raise RuntimeError("Некорректный cert[0] в APK")
            cert0 = block[cp:cp + cert_len]
            got = hashlib.sha256(cert0).hexdigest()
            if not secrets.compare_digest(got, expected_hex.lower()):
                raise RuntimeError("ОШИБКА БЕЗОПАСНОСТИ: сертификат подписи APK не совпадает с W-music!")
            # Verify signer public_key bytes appear inside cert[0] DER
            sig_pos = sd_end + 8 if pair_id == 0xF05368C0 else sd_end
            if sig_pos + 4 > signer_end:
                raise RuntimeError("Отсутствует блок signatures в APK")
            sigs_len = struct.unpack_from("<I", block, sig_pos)[0]
            pk_pos = sig_pos + 4 + sigs_len
            if pk_pos + 4 > signer_end:
                raise RuntimeError("Отсутствует public_key в APK")
            pk_len = struct.unpack_from("<I", block, pk_pos)[0]
            pk_pos += 4
            if pk_len <= 0 or pk_pos + pk_len > signer_end:
                raise RuntimeError("Некорректный public_key в APK")
            pub_bytes = block[pk_pos:pk_pos + pk_len]
            if pub_bytes not in cert0:
                raise RuntimeError("Ключ подписанта APK не совпадает с cert[0]")
            signer_count += 1
            sp = signer_end
        if signer_count != 1:
            raise RuntimeError("Недопустимое число подписантов APK")
    if v2_blocks != 1 or v3_blocks > 1:
        raise RuntimeError(f"Недопустимая структура блоков подписи APK (v2={v2_blocks}, v3={v3_blocks})")


def download_and_verify_apk(custom_url=None) -> bytes:
    urls = [custom_url] if custom_url else DEFAULT_APK_URLS
    last_err = None
    for u in urls:
        try:
            print(f"Загрузка APK: {u}")
            req = urllib.request.Request(u, headers={"User-Agent": "WMusicInstaller/1.2"})
            with urllib.request.urlopen(req, timeout=25) as resp:
                parsed = urllib.parse.urlparse(resp.geturl())
                final_host = (parsed.hostname or "").lower()
                is_dev_lan = bool(custom_url and _is_private_host(final_host))
                if not is_dev_lan:
                    if parsed.scheme != "https" or final_host not in ALLOWED_PUBLIC_HOSTS:
                        raise RuntimeError(f"Заблокирован недоверенный URL: {parsed.scheme}://{final_host}")
                chunks = bytearray()
                while True:
                    b = resp.read(32768)
                    if not b:
                        break
                    chunks += b
                    if len(chunks) > MAX_APK_BYTES:
                        raise RuntimeError("APK превышает лимит размера")
            apk_bytes = bytes(chunks)
            verify_apk_cert_pin(apk_bytes, EXPECTED_CERT_SHA256)
            print(f"✓ Подпись APK проверена (SHA-256 OK, {len(apk_bytes) / 1024:.1f} КБ)")
            return apk_bytes
        except Exception as e:
            last_err = e
    raise RuntimeError(f"Не удалось скачать/проверить W-music.apk: {last_err}")


def auto_discover_adb():
    print("Ищу часы с включённой «Отладкой по Wi-Fi» в локальной сети...")
    print("(Экран часов должен быть включён, VPN на телефоне/ПК — выключен)")
    prefixes = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = ipaddress.IPv4Address(s.getsockname()[0])
        s.close()
        if ip.is_private:
            prefixes.add(".".join(str(ip).split(".")[:3]))
    except Exception:
        pass
    prefixes.add("172.20.10")
    if len(prefixes) == 1:
        prefixes.update(["192.168.1", "192.168.0"])

    sorted_prefixes = sorted(prefixes)
    print(f"  Сканирую подсети: {', '.join(p + '.x' for p in sorted_prefixes)} (порт 5555)...")

    def probe(target_ip):
        try:
            with socket.create_connection((target_ip, 5555), timeout=1.15) as s:
                s.settimeout(1.15)
                payload = b"host::\x00"
                hdr = struct.pack("<6I", CMD_CNXN, 0x01000000, 4096, len(payload), sum(payload), CMD_CNXN ^ 0xFFFFFFFF)
                s.sendall(hdr + payload)
                if s.recv(4) in (b"CNXN", b"AUTH"):
                    return f"{target_ip}:5555"
        except Exception:
            return None
        return None

    targets = [f"{p}.{i}" for p in sorted_prefixes for i in range(1, 255)]
    with ThreadPoolExecutor(max_workers=64) as ex:
        found = [r for r in ex.map(probe, targets) if r]
    if not found:
        print("  Первая попытка не нашла часы — делаю повторный проход (разбудите экран часов)...")
        with ThreadPoolExecutor(max_workers=64) as ex:
            found = [r for r in ex.map(probe, targets) if r]
    return found


def main():
    print("=== W-music Installer (iPhone a-Shell / Python) ===")
    custom_apk = sys.argv[1] if len(sys.argv) > 1 and sys.argv[1].startswith("http") else None
    addr = ""
    while not addr:
        found = auto_discover_adb()
        if len(found) == 1:
            addr = found[0]
            print(f"✓ Найдены часы: {addr}")
        elif len(found) > 1:
            print("Найдены устройства:")
            for idx, item in enumerate(found, 1):
                print(f"  {idx}) {item}")
            pick = input("Выберите номер [1]: ").strip() or "1"
            addr = found[int(pick) - 1] if pick.isdigit() and 1 <= int(pick) <= len(found) else found[0]
        else:
            print("Часы не найдены. Проверьте: 1) экран часов включён, 2) VPN выключен, 3) в Настройках iPhone у a-Shell разрешена «Локальная сеть».")
            raw = input("Нажмите Enter чтобы искать снова, введите IP:ПОРТ вручную, или 'q' для выхода: ").strip()
            if raw.lower() in ("q", "quit", "exit"):
                return
            if raw:
                addr = raw if ":" in raw else f"{raw}:5555"

    print(f"[1/5] Подключение по ADB к {addr}...")
    adb = ADB(addr)
    try:
        model = adb.shell("getprop ro.product.model")
        print(f"✓ Подключено! Модель часов: {model}")
        remote = f"/data/local/tmp/wmusic_{secrets.token_hex(4)}.apk"
        print("[2/5] Скачивание, проверка подписи и передача W-music.apk на часы...")
        apk_bytes = download_and_verify_apk(custom_apk)
        adb.push_stream(remote, io.BytesIO(apk_bytes), len(apk_bytes))
        print("[3/5] Установка W-music на часы...")
        def _pm_install():
            res = adb.shell(f"pm install -r '{remote}'")
            if "Success" not in res:
                print("  Применяю обход Huawei packageinstaller...")
                try:
                    adb.shell("pm disable-user --user 0 com.android.packageinstaller")
                    res = adb.shell(f"pm install -r '{remote}'")
                finally:
                    try:
                        adb.shell("pm enable com.android.packageinstaller")
                    except Exception:
                        pass
            return res

        out = _pm_install()
        if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in out:
            print("  Обнаружена старая версия с другой подписью — переустанавливаю W-music...")
            adb.shell(f"pm uninstall {PKG}")
            out = _pm_install()
        adb.shell(f"rm -f '{remote}'")
        if "Success" not in out:
            raise RuntimeError(f"Ошибка установки: {out}")
        print("✓ W-music установлен!")

        print("[4/5] Выдача прав для стабильного фона и автообновлений...")
        for c in [
            "pm enable com.android.packageinstaller",
            f"dumpsys deviceidle whitelist +{PKG}",
            f"cmd appops set {PKG} RUN_IN_BACKGROUND allow",
            f"cmd appops set {PKG} RUN_ANY_IN_BACKGROUND allow",
            f"cmd appops set {PKG} WAKE_LOCK allow",
            f"cmd appops set {PKG} REQUEST_INSTALL_PACKAGES allow",
        ]:
            adb.shell(c)
        print("[5/5] Запуск W-music на часах...")
        adb.shell(f"am start -n {PKG}/.MainActivity")
        print("✓ ГОТОВО! W-music запущен на часах.")
        print("  Совет: выключите «Отладку по Wi-Fi» на часах, чтобы экономить батарею.")
    finally:
        adb.close()


if __name__ == "__main__":
    main()
