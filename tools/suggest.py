#!/usr/bin/env python3
"""Puts your Watchlist on the TV for Free My TV's home screen (the Watchlist row, after Continue).

The list lives in a JSON file you keep (never in git). It holds items[] (what shows, in order) and removed[]
(what stays out). Re-pushing the same list never brings back a hold-OK removal; an id back in items[]
after being absent shows again; an id in removed[] stays out. Hold OK on a card to remove it on the TV; `status` shows those removals
so this file can be synced to match.

    {"items": ["movie:603", {"kind": "tv", "id": 1396}, {"kind": "movie", "id": "tt0111161"}],
     "removed": ["movie:27205"]}

    python3 tools/suggest.py push watchlist.json          # TV from $TV, else 192.168.1.9
    python3 tools/suggest.py 192.168.1.50 push watchlist.json
    python3 tools/suggest.py status                       # what's on the row + what's held out

The file goes to the app's own folder on the TV (adb can write there, and the app needs no permission); where
the TV keeps adb out of it (Android 11, Fire OS 8), it goes through the app itself (`content write` to its
WatchlistInbox, which only adb may use). The home screen imports it the next time it opens.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.parse

INBOX = '/sdcard/Android/data/io.freemytv/files/watchlist'
NAME = 'watchlist.json'
DEFAULT_TV = '192.168.1.9'   # tools/tv.sh default
SERIAL = []   # -s <ip>:5555 once connected, so a phone or another TV on adb doesn't get in the way


def adb(*args):
    return subprocess.run(['adb', *SERIAL, *args], capture_output=True, text=True)


def key_of(entry):
    if isinstance(entry, str):
        key = entry
    elif isinstance(entry, dict):
        kind = str(entry.get('kind', 'movie')).strip().lower()
        raw = entry.get('id', entry.get('tmdbId', ''))
        key = '%s:%s' % (kind, raw)
    else:
        return None
    m = re.fullmatch(r'(movie|tv):([0-9]+|tt[0-9]+)', key.strip())
    return m.group(0) if m else None


def norm_item(entry):
    if isinstance(entry, dict) and 'id' not in entry and 'tmdbId' not in entry and 'tmdb' in entry:
        kind = str(entry.get('kind', 'movie')).strip().lower()
        return {'kind': kind, 'id': entry.get('tmdb')}
    return entry


def load_list(path):
    try:
        with open(path, encoding='utf-8') as f:
            o = json.load(f)
    except (OSError, ValueError) as e:
        return None, 'Could not read %s: %s' % (path, e)
    if not isinstance(o, dict):
        return None, '%s must hold an object with items[] and removed[].' % path
    if isinstance(o.get('lists'), list) and o['lists']:
        first = o['lists'][0] if isinstance(o['lists'][0], dict) else {}
        raw = first.get('items', [])
        if not isinstance(raw, list):
            return None, '%s: lists[0].items must be a list.' % path
        o = {'items': [norm_item(e) for e in raw], 'removed': o.get('removed', [])}
    else:
        o['items'] = [norm_item(e) for e in o.get('items', [])]
    items, removed = o.get('items', []), o.get('removed', [])
    if not isinstance(items, list) or not isinstance(removed, list):
        return None, '%s: items and removed must both be lists.' % path
    bad = [e for e in items if key_of(e) is None] + [e for e in removed if key_of(e) is None]
    if bad:
        return None, '%s: not titles: %s (use "movie:603", {"kind": "tv", "id": 1396} or {"kind": "movie", "id": "tt0111161"}).' % (path, bad[:3])
    return o, None


def connect(ip):
    target = ip if ':' in ip else ip + ':5555'
    r = adb('connect', target)
    if 'connected' not in r.stdout:
        print(f'Could not connect to {target}: {(r.stdout + r.stderr).strip()}')
        return False
    SERIAL[:] = ['-s', target]
    return True


def check_tv():
    listed = adb('shell', 'pm', 'list', 'packages', 'io.freemytv')
    if listed.returncode != 0:
        print('No TV connected: give its IP address first (adb devices lists the connected ones).')
        return False
    if 'package:io.freemytv' not in listed.stdout.split():
        print('Free My TV is not installed on this TV.')
        return False
    return True


def push(path):
    data, err = load_list(path)
    if err:
        print(err)
        return 1
    print(f'{path}: {len(data.get("items", []))} listed, {len(data.get("removed", []))} held out.')
    if not check_tv():
        return 1
    # Android 11 (Fire OS 8 too) keeps adb out of other apps' Android/data folders: then through the app itself.
    direct = adb('shell', 'mkdir', '-p', INBOX).returncode == 0
    if not direct:
        # exec-in brings back nothing the TV prints: check once that its Free My TV has the way in.
        probe = adb('shell', 'content', 'query', '--uri', 'content://io.freemytv.watchlist/status')
        if 'Could not find provider' in probe.stdout + probe.stderr:
            print('This TV keeps adb out of the app\'s folder, and the Free My TV on it is too old for the other way '
                  'in: install the new FreeMyTV.apk (see Install), then push again.')
            return 1
    body = json.dumps(data, ensure_ascii=False).encode('utf-8')
    if direct:
        tmp = '/tmp/%s' % NAME
        with open(tmp, 'wb') as f:
            f.write(body)
        r = adb('push', tmp, '%s/%s' % (INBOX, NAME))
        os.remove(tmp)
    else:
        uri = f'content://io.freemytv.watchlist/{urllib.parse.quote(NAME)}?size={len(body)}'
        r = subprocess.run(['adb', *SERIAL, 'exec-in', 'content', 'write', '--uri', uri], input=body,
                           capture_output=True)
    if r.returncode != 0:
        out = (r.stdout + r.stderr) if isinstance(r.stdout, str) else ''
        print(f'Could not send {path}: {out.strip()}')
        return 1
    n = len(data.get('items', []))
    print(f'Sent {path} ({n} listed). Open the home screen to import it.')
    return 0


def status():
    if not check_tv():
        return 1
    r = adb('shell', 'content', 'query', '--uri', 'content://io.freemytv.watchlist/status')
    if 'Could not find provider' in r.stdout + r.stderr:
        print('The Free My TV on this TV has no Watchlist yet: install the new FreeMyTV.apk (see Install).')
        return 1
    listed, removed = [], []
    for line in (r.stdout or '').splitlines():
        m = re.search(r'key=([^,]+),\s*state=(\w+)', line)
        if not m:
            continue
        (listed if m.group(2) == 'listed' else removed).append(m.group(1).strip())
    if not listed and not removed:
        print('Watchlist on the TV is empty (nothing pushed yet, or all removed).')
        return 0
    print(f'Watchlist on the TV ({len(listed)} listed, {len(removed)} held out):')
    for k in listed:
        print(f'  {k}')
    if removed:
        print('Held out (hold-OK removals; add to removed[] in your file to keep them out):')
        for k in removed:
            print(f'  {k}')
    return 0


def main():
    args = sys.argv[1:]
    if not shutil.which('adb'):
        print('adb not found: install the Android platform tools (see the README).')
        return 1
    tv = os.environ.get('TV', '')
    # An IP first (photos.py convention); then the command. Default: tools/tv.sh's TV.
    if len(args) >= 2 and ('.' in args[0] or ':' in args[0]) and args[1] in ('push', 'status'):
        tv, args = args[0], args[1:]
    if not args or args[0] in ('-h', '--help'):
        print(__doc__.strip())
        return 0 if args else 2
    if not tv:
        tv = DEFAULT_TV
    if not connect(tv):
        return 1
    if args[0] == 'push' and len(args) == 2:
        return push(args[1])
    if args[0] == 'status' and len(args) == 1:
        return status()
    print('Use: suggest.py [tv-ip] push <file> | suggest.py [tv-ip] status')
    return 2


if __name__ == '__main__':
    sys.exit(main())
