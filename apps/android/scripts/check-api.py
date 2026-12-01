#!/usr/bin/env python3
"""Check compiled constant-pool references against the installed SDK API history.
This checks API availability, not runtime/vendor behavior or D8 desugaring correctness.
"""
import json
from pathlib import Path
import struct
import sys
import xml.etree.ElementTree as ET

classes_root, xml_path = map(Path, sys.argv[1:3])
minimum = int(sys.argv[3])
api = {c.attrib['name']: c for c in ET.parse(xml_path).findall('class')}
refs = set()
for path in classes_root.rglob('*.class'):
    data = path.read_bytes()
    at = 8
    def u2():
        global at
        value = struct.unpack_from('>H', data, at)[0]
        at += 2
        return value
    count = u2()
    pool = [None] * count
    i = 1
    while i < count:
        kind = data[at]
        at += 1
        if kind == 1:
            n = u2()
            pool[i] = data[at:at+n].decode('utf-8', errors='replace')
            at += n
        elif kind in (7, 8, 16, 19, 20):
            pool[i] = (kind, u2())
        elif kind in (9, 10, 11, 12, 17, 18):
            pool[i] = (kind, u2(), u2())
        elif kind in (3, 4):
            at += 4
        elif kind in (5, 6):
            at += 8
            i += 1
        elif kind == 15:
            at += 3
        else:
            raise ValueError(f'Unknown class constant {kind}')
        i += 1
    for item in pool:
        if not isinstance(item, tuple) or item[0] not in (9, 10, 11):
            continue
        owner = pool[pool[item[1]][1]]
        name_type = pool[item[2]]
        name, descriptor = pool[name_type[1]], pool[name_type[2]]
        refs.add((owner, 'field' if item[0] == 9 else 'method', name if item[0] == 9 else name+descriptor))

def lookup(owner, kind, member, seen=None):
    seen = set() if seen is None else seen
    if owner in seen or owner not in api:
        return None
    seen.add(owner)
    c = api[owner]
    base = float(c.attrib.get('since', '1'))
    for m in c.findall(kind):
        if m.attrib['name'] == member:
            return max(base, float(m.attrib.get('since', str(base))))
    for parent in c.findall('extends')+c.findall('implements'):
        value = lookup(parent.attrib['name'], kind, member, seen)
        if value is not None:
            return max(base, value)
    return None

checked, unresolved, too_new = [], [], []
for owner, kind, member in sorted(refs):
    if owner not in api:
        continue
    value = lookup(owner, kind, member)
    entry = {'owner': owner, 'kind': kind, 'member': member, 'since': value}
    if value is None:
        unresolved.append(entry)
    else:
        checked.append(entry)
        if value > minimum:
            too_new.append(entry)
report = {'minimum': minimum, 'checked_count': len(checked), 'too_new': too_new,
          'unresolved': unresolved, 'references': checked,
          'scope': 'Class references present in SDK API history; vendor behavior and runtime not checked'}
print(json.dumps(report, ensure_ascii=False, indent=2))
if too_new:
    sys.exit(1)
