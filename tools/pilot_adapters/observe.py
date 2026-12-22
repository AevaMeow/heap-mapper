"""Capture independent observations for the four trusted pilot builds only."""
import argparse
import re
import subprocess
from os import environ
from pathlib import Path

from adapt import write
from domain import ABI, CELL_DRIVER, CONTROLS, Refusal, digest, project
import ktest
from google_test import cases


def probe_source(c, driver):
    # Replace the one call site, evaluate its original argument once, pass it on unchanged.
    target = 'TEST_FUNCTION' if c.driver == CELL_DRIVER else c.function
    pattern = rf'(?m)^    {target}\((index\[\d+\] \? &nodes\[index\[\d+\]-1\] : 0)\);$'
    def replace(m):
        # Compare addresses with BOTH declared live slots. No dereference through the observed pointer.
        def slot(expr): return f'(({expr}) == 0 ? 0 : ({expr}) == &nodes[0] ? 1 : ({expr}) == &nodes[1] ? 2 : -1)'
        fmt = ' '.join(['%d'] * (2 + len(c.links)))
        fields = ', '.join(slot('nodes[i].' + k) for k in c.links)
        return (f'    {c.type} *observed_root = {m[1]};\n'
                f'    fprintf(stderr, "HM_ROOT %d\\n", {slot("observed_root")});\n'
                f'    for (int i=0; i<2; ++i) fprintf(stderr, "HM_SLOT {fmt}\\n", i+1, nodes[i].{c.scalar}, {fields});\n'
                f'    {target}(observed_root);')
    body, count = re.subn(pattern, replace, driver.read_text())
    if count != 1: raise ValueError('unknown driver call site')
    return ('#include <stdio.h>\n#if !defined(__x86_64__) || __BYTE_ORDER__ != __ORDER_LITTLE_ENDIAN__\n'
            '#error wrong ABI\n#endif\ntypedef char abi_check[sizeof(int)==4 && sizeof(void*)==8 && sizeof(long)==8 ? 1 : -1];\n' + body)


def observed_graph(c, stderr):
    roots = re.findall(r'^HM_ROOT (-?\d+)$', stderr, re.M)
    rows = re.findall(r'^HM_SLOT (.+)$', stderr, re.M)
    if len(roots) != 1 or len(rows) != 2: return None
    def ref(i):
        if i not in (0, 1, 2): raise ValueError('unregistered address')
        return 'slot' + str(i) if i else None
    slots = {}
    for row in rows:
        i, value, *links = map(int, row.split())
        if i not in (1, 2) or ref(i) in slots or len(links) != len(c.links): raise ValueError('bad slot observation')
        slots[ref(i)] = (value, {k:ref(v) for k, v in zip(c.links, links)})
    return project(c, ref(int(roots[0])), slots)


def capture(argv, cwd, out, stem, env=None):
    stdout, stderr = out/(stem+'.stdout'), out/(stem+'.stderr')
    with stdout.open('xb') as so, stderr.open('xb') as se:
        try:
            p = subprocess.run(argv, cwd=cwd, env=env, stdin=subprocess.DEVNULL, stdout=so, stderr=se, timeout=120)
            code, status = p.returncode, 'SUCCEEDED' if p.returncode == 0 else 'FAILED'
        except subprocess.TimeoutExpired:
            code, status = None, 'TIMEOUT'
    return dict(status=status, exit_code=code, stdout=stdout.name, stderr=stderr.name, argv=list(map(str, argv)))


def klee(args, c, base):
    if digest(args.driver) != c.driver: raise ValueError('wrong driver')
    cpp = args.control == 'cpp_nullptr'
    # Include lookup must resolve to the pinned control, not a second local copy.
    probe = args.out / ('observed.cpp' if cpp else 'observed.c')
    probe.write_text(probe_source(c, args.driver))
    binary = args.out/'probe'
    prefix = args.runtime.resolve()
    argv = ['clang++' if cpp else 'clang', '-std=c++17' if cpp else '-std=c11', '-O0',
            '-I'+str(args.source.resolve().parent), '-I'+str(prefix/'include'), probe, '-L'+str(prefix/'lib'),
            '-Wl,-rpath,'+str(prefix/'lib'), '-lkleeRuntest', '-o', binary]
    build = capture(argv, args.out, args.out, 'build')
    write(args.out/'build.json', build)
    if build['status'] != 'SUCCEEDED': raise ValueError('probe build failed')
    for p in sorted(args.input.glob('*.ktest')):
        r = dict(base, test_id=p.stem, input_sha256=digest(p), driver_sha256=c.driver,
                 executable_sha256=digest(binary))
        errors = list(p.parent.glob(p.stem + '.*.err'))
        try:
            ktest.decode(p.read_bytes(), c)  # never feed an out-of-domain index to the native driver
        except Refusal as error:
            r['execution'] = dict(status='NOT_ATTEMPTED', reason=str(error))
        if 'execution' in r:
            pass
        elif errors:
            r['execution'] = dict(status='NOT_ATTEMPTED', reason='generator error sidecar', sidecars=[e.name for e in errors])
        else:
            r['execution'] = capture([binary], args.out, args.out, p.stem, dict(environ, KTEST_FILE=str(p.resolve())))
            r['precall_graph'] = observed_graph(c, (args.out/r['execution']['stderr']).read_text())
        write(args.out/(p.stem+'.json'), r)


def utbot(args, c, base):
    # The unmodified generated makefiles resolve the target and test TU inside this project.
    q = args.source.resolve().parent
    generated = q/'tests'/(args.source.name.replace('.', '_dot_') + '_test.cpp')
    if args.input.resolve() != generated: raise ValueError('expected generated test inside matching pilot project')
    for name, _ in cases(generated.read_text()):
        r = dict(base, test_id=name, input_sha256=digest(generated), driver_sha256=None)
        if name.startswith('regression.'):
            exe = capture(['make', '-s', '-f', 'tests/makefiles/'+args.control+'.mk', 'GTEST_FLAGS=--gtest_filter='+name, 'run'],
                          q, args.out, name)
            stdout = (args.out/exe['stdout']).read_text(errors='replace')
            # A control may print "7" or "42" without a newline just before Google's OK marker.
            if exe['status'] == 'SUCCEEDED' and not (re.search(r'^\[ RUN\s+\] '+re.escape(name)+r'$', stdout, re.M)
                    and re.search(r'\[\s+OK\s+\] '+re.escape(name)+r'(?:\s|$)', stdout)
                    and '[  PASSED  ] 1 test.' in stdout):
                exe['status'] = 'NOT_CONFIRMED'
            r['execution'] = exe
        else:
            r['execution'] = dict(status='NOT_ATTEMPTED', reason='only unmodified regression tests executed')
        write(args.out/(name+'.json'), r)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('tool', choices=['klee','utbot'])
    parser.add_argument('--control', choices=CONTROLS, required=True)
    for key in ('input','source','out'): parser.add_argument('--'+key,type=Path,required=True)
    parser.add_argument('--driver',type=Path)
    parser.add_argument('--runtime',type=Path,help='upstream KLEE prefix containing include/ and lib/')
    args = parser.parse_args()
    c = CONTROLS[args.control]
    suffix = '.cpp' if args.control == 'cpp_nullptr' else '.c'
    if args.source.name != args.control + suffix or digest(args.source) != c.source: raise ValueError('wrong target source')
    args.out = args.out.resolve()
    args.out.mkdir(parents=True,exist_ok=False)
    (klee if args.tool == 'klee' else utbot)(args, c, dict(control=args.control, source_sha256=c.source, abi=ABI))
