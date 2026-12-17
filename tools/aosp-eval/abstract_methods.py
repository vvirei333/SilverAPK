import os, struct, pathlib, glob, sys

DEX_DIR = os.environ.get('SVC_DEX_DIR', '/tmp/aosp-eval/svcdex')

def uleb(data, off):
    res=0; shift=0
    while True:
        b=data[off]; off+=1
        res |= (b & 0x7f) << shift
        if not (b & 0x80): break
        shift += 7
    return res, off

def get_strings(data):
    n, off = struct.unpack_from('<II', data, 56); out=[]
    for i in range(n):
        so, = struct.unpack_from('<I', data, off+4*i)
        ln, p = uleb(data, so)
        out.append(data[p:p+ln].split(b'\0')[0].decode('utf-8','replace'))
    return out

def get_types(data, strs):
    n, off = struct.unpack_from('<II', data, 64)
    return [strs[struct.unpack_from('<I', data, off+4*i)[0]] for i in range(n)]

def get_protos(data, strs, types):
    n, off = struct.unpack_from('<II', data, 72)
    out=[]
    for i in range(n):
        shorty_idx, return_type_idx, params_off = struct.unpack_from('<III', data, off+12*i)
        ret = types[return_type_idx]
        params=[]
        if params_off:
            size, = struct.unpack_from('<I', data, params_off)
            for j in range(size):
                tidx, = struct.unpack_from('<H', data, params_off + 4 + 2*j)
                params.append(types[tidx])
        out.append((ret, params))
    return out

def get_methods(data, strs, types, protos):
    n, off = struct.unpack_from('<II', data, 88)
    out=[]
    for i in range(n):
        class_idx, proto_idx, name_idx = struct.unpack_from('<HHI', data, off+8*i)
        ret, params = protos[proto_idx]
        desc = '(' + ''.join(params) + ')' + ret
        out.append((types[class_idx], strs[name_idx], desc))
    return out

def get_classes(data, ty):
    n, off = struct.unpack_from('<II', data, 96); out=[]
    for i in range(n):
        vals = struct.unpack_from('<8I', data, off+32*i)
        class_idx, access, super_idx, interfaces_off, source_idx, ann_off, class_data_off, static_vals = vals
        out.append({
            'desc': ty[class_idx], 'access': access,
            'super': ty[super_idx] if super_idx != 0xffffffff else None,
            'interfaces_off': interfaces_off, 'class_data_off': class_data_off,
            'data': data,
        })
    return out

def parse_class_data(c):
    data=c['data']; off=c['class_data_off']
    if off == 0: return []
    sf, off = uleb(data, off); inf, off = uleb(data, off); dm, off = uleb(data, off); vm, off = uleb(data, off)
    for _ in range(sf + inf):
        _, off = uleb(data, off); _, off = uleb(data, off)
    methods=[]
    for count in (dm, vm):
        idx=0
        for _ in range(count):
            diff, off = uleb(data, off); idx += diff
            flags, off = uleb(data, off); code_off, off = uleb(data, off)
            methods.append((idx, flags, code_off))
    return methods

def get_interfaces(c, ty):
    off=c['interfaces_off']; data=c['data']; out=[]
    if off:
        n, = struct.unpack_from('<I', data, off)
        for i in range(n):
            tidx, = struct.unpack_from('<H', data, off+4+2*i)
            out.append(ty[tidx])
    return out

dexes=[]
for f in sorted(glob.glob(DEX_DIR + '/classes*.dex')):
    data=pathlib.Path(f).read_bytes(); strs=get_strings(data); ty=get_types(data, strs); protos=get_protos(data, strs, ty)
    methods=get_methods(data, strs, ty, protos); classes=get_classes(data, ty)
    dexes.append((data, ty, methods, classes))

target = sys.argv[1]
if not target.startswith('L'): target = 'L' + target.replace('.','/') + ';'

# build global descriptor -> class info and method idx -> signature
info={}; meths=[]; classmethodidx={}
for data, ty, methods, classes in dexes:
    base=len(meths); meths.extend(methods)
    for c in classes:
        info[c['desc']] = (c, base, ty)

def collect(desc, seen=None):
    if seen is None: seen=set()
    if desc in seen or desc not in info: return []
    seen.add(desc)
    c, base, ty = info[desc]
    res=[]
    # abstract methods declared here
    for midx, flags, code in parse_class_data(c):
        if flags & 0x400 and not (flags & 0x8): # abstract, not static
            cls, name, mdesc = meths[base+midx]
            res.append((name, mdesc))
    # interfaces: collect their abstract methods
    for itf in get_interfaces(c, ty):
        res += collect(itf, seen)
    # superclass if it is abstract (not Object)
    sup=c['super']
    if sup and sup in info:
        supcls = info[sup][0]
        if supcls['access'] & 0x400:
            res += collect(sup, seen)
    return res

res=[]
seen_pair=set()
for name, desc in collect(target):
    if (name, desc) in seen_pair: continue
    seen_pair.add((name, desc)); res.append((name, desc))
for name, desc in res:
    print(name, desc)
