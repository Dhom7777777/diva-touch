"""Splits core.pak into code and private files, and puts it back together.

python3 tools/assets.py split path/to/core.pak
python3 tools/assets.py build

ui/       menu and song screen code, with @@ASSET:name@@ where a game file was
private/  game files, fonts and the signing key. Never commit this folder.
"""
import base64, json, os, re, sys, zlib
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pak

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UI = os.path.join(ROOT, 'ui')
PAK = os.path.join(ROOT, 'private', 'pak')
EMB = os.path.join(ROOT, 'private', 'embedded')
OUT = os.path.join(ROOT, 'app', 'generated', 'assets', 'data', 'core.pak')
INDEX = os.path.join(UI, 'pak-index.json')

CODE = {'ui/main': 'main.html', 'ui/stage': 'stage.html', 'ui/f_hud': 'f_hud.js'}
EXT = {'webp': 'webp', 'png': 'png', 'jpeg': 'jpg', 'mpeg': 'mp3', 'ttf': 'ttf', 'otf': 'otf', 'woff2': 'woff2'}

DATA_LINE = re.compile(r'^(\s*(?:const |let |var )?([\w.]+(?:\[\'\w+\'\])?)\s*=\s*)([{\[].*[}\]])(;?\s*)$')
DATA_URI = re.compile(r'(data:[\w.+-]+/([\w.+-]+);base64,)([A-Za-z0-9+/]{40,}={0,2})')
BARE_B64 = re.compile(r'(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{400,}={0,2}')
MARK = re.compile(r'@@ASSET:([\w.-]+)@@')


def save(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, 'wb') as f:
        f.write(data)


def load(path):
    with open(path, 'rb') as f:
        return f.read()


def split_code(name, text):
    stem = name.split('.')[0]
    count = 0

    def put(data, label, ext):
        nonlocal count
        count += 1
        label = re.sub(r'\W+', '_', label).strip('_')
        fname = '%s-%03d-%s.%s' % (stem, count, label, ext)
        save(os.path.join(EMB, fname), data)
        return '@@ASSET:%s@@' % fname

    def b64(s, label, ext):
        try:
            raw = base64.b64decode(s, validate=True)
        except ValueError:
            raw = b''
        if base64.b64encode(raw).decode() == s:
            return put(raw, label, ext)
        return put(s.encode(), label, 'b64')

    out = []
    for i, line in enumerate(text.split('\n'), 1):
        m = DATA_LINE.match(line)
        if m and len(line) > 2500 and (';base64,' in line or 'AET' in m.group(2) or 'F_HUD_DATA' in m.group(2) or BARE_B64.search(line)):
            line = m.group(1) + put(m.group(3).encode(), m.group(2), 'json') + m.group(4)
        else:
            var = re.search(r'\b([A-Za-z_][\w.]{1,40})\s*=\s*["\']', line[:300])
            label = var.group(1) if var else 'line%d' % i
            line = DATA_URI.sub(lambda k: k.group(1) + b64(k.group(3), label, EXT.get(k.group(2), 'bin')), line)
            line = BARE_B64.sub(lambda k: b64(k.group(0), label, 'bin'), line)
        out.append(line)
    return '\n'.join(out)


def join_code(text, missing):
    def get(m):
        path = os.path.join(EMB, m.group(1))
        if not os.path.exists(path):
            missing.append('private/embedded/' + m.group(1))
            return ''
        data = load(path)
        return data.decode() if path.endswith(('.json', '.b64')) else base64.b64encode(data).decode()
    return MARK.sub(get, text)


def split(src):
    head, entries = pak.read(src)
    index = {'head': head.hex(), 'entries': []}
    for eid, mime, flags, blob, _ in entries:
        data = pak.xor(blob)
        if flags & 1:
            data = zlib.decompress(data)
        if eid in CODE:
            fname = CODE[eid]
            save(os.path.join(UI, fname), split_code(fname, data.decode()).encode())
        else:
            fname = eid.replace('/', '__')
            save(os.path.join(PAK, fname), data)
        index['entries'].append([eid, mime, flags, fname])
    save(INDEX, (json.dumps(index, indent=1) + '\n').encode())
    print('split', len(entries), 'entries')


def build():
    index = json.loads(load(INDEX))
    missing, entries = [], []
    for eid, mime, flags, fname in index['entries']:
        if eid in CODE:
            data = join_code(load(os.path.join(UI, fname)).decode(), missing).encode()
        else:
            path = os.path.join(PAK, fname)
            if not os.path.exists(path):
                missing.append('private/pak/' + fname)
                continue
            data = load(path)
        entries.append([eid, mime, flags, pak.pack(data, flags), len(data)])
    if missing:
        print('%d private files are missing, so core.pak was not built.' % len(missing))
        for p in missing[:20]:
            print('  ' + p)
        if len(missing) > 20:
            print('  ... and %d more' % (len(missing) - 20))
        sys.exit('See "Files you need to supply" in README.md.')
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    pak.write(OUT, bytes.fromhex(index['head']), entries)
    print('built', os.path.relpath(OUT, ROOT), 'with', len(entries), 'entries')


if __name__ == '__main__':
    if len(sys.argv) == 3 and sys.argv[1] == 'split':
        split(sys.argv[2])
    elif len(sys.argv) == 2 and sys.argv[1] == 'build':
        build()
    else:
        sys.exit(__doc__)
