"""Offline pilot adapters. Native test inputs are data, never commands."""
import argparse
import json
import subprocess
from hashlib import sha256
from pathlib import Path

import google_test
import ktest
from domain import ABI, CONTROLS, Refusal, digest


def write(path, obj):
    with path.open('x') as out:
        json.dump(obj, out, indent=2, ensure_ascii=False)
        out.write('\n')


def observation(report, directory, graph):
    if not directory:
        return
    # Sidecars refer to a particular test in a particular source artifact.
    path = directory / (report['test_id'] + '.json')
    if not path.is_file():
        return
    data = json.loads(path.read_bytes())
    for key in ('control', 'test_id', 'input_sha256', 'driver_sha256', 'source_sha256', 'abi'):
        if data.get(key) != report.get(key):
            raise ValueError(f'observation binding mismatch: {key}')
    report['observation_file'] = str(path.resolve())  # provenance; logs are relative to the sidecar
    report['observation_sha256'] = digest(path)
    report['execution'] = data['execution']
    actual = data.get('precall_graph')
    if graph is not None and actual is not None:
        report['input_correspondence'] = 'MATCH' if actual == graph else 'MISMATCH'
    else:
        report['correspondence_reason'] = 'no pair of reconstructed graph and independent pre-call snapshot'


def run(opts):
    c = CONTROLS[opts.control]
    if digest(opts.source) != c.source: raise ValueError('control source revision mismatch')
    if opts.tool == 'klee' and (not opts.driver or digest(opts.driver) != c.driver):
        raise ValueError('KLEE driver revision mismatch')
    policy = opts.requirements.read_bytes()
    original = opts.input.resolve()
    if opts.tool == 'klee':
        files = sorted(original.glob('*.ktest'))
        if not files: raise ValueError('no KTest files')
    else:
        content = original.read_bytes()
        tests = list(google_test.cases(content.decode('utf-8')))
        if not tests: raise ValueError('no supported GoogleTest inventory; inspect source')
    out = opts.output_dir.resolve()
    if out == original or original in out.parents: raise ValueError('output overlaps input')
    out.mkdir(parents=True, exist_ok=False)
    raw = out / 'original'
    raw.mkdir()
    (out / 'requirements.json').write_bytes(policy)
    if opts.tool == 'klee':
        (raw / opts.driver.name).write_bytes(opts.driver.read_bytes())
        inventory = [(p.stem, p, None) for p in files]
    else:
        (raw / original.name).write_bytes(content)
        inventory = [(name, original, tokens) for name, tokens in tests]
    summary = []
    for i, (name, p, tokens) in enumerate(inventory, 1):
        case = out / f'case-{i:03d}'
        case.mkdir()
        graph = None
        data = p.read_bytes() if opts.tool == 'klee' else content
        if opts.tool == 'klee': (raw / p.name).write_bytes(data)
        report = dict(tool=opts.tool, tool_version='3.2' if opts.tool == 'klee' else '2024.3.0',
                      version_basis='selected pilot contract', abi=ABI, control=opts.control, function=c.function,
                      test_id=name, source_sha256=c.source, original_format='KTest v3' if opts.tool == 'klee' else 'GoogleTest C++',
                      original_file='../original/' + p.name, input_sha256=sha256(data).hexdigest(),
                      driver_sha256=c.driver if opts.tool == 'klee' else None,
                      storage_capacity=2 if opts.tool == 'klee' else None, projection='ROOT_REACHABLE',
                      requirements_file='../requirements.json', requirements_sha256=sha256(policy).hexdigest(),
                      input_correspondence='NOT_EVALUATED',
                      execution={'status':'NOT_EVALUATED', 'reason':'no bound observation supplied'},
                      representation='NOT_EVALUATED', task='NOT_EVALUATED')
        try:
            graph = ktest.decode(data, c) if opts.tool == 'klee' else google_test.decode(tokens, c)
            write(case / 'test-data.json', graph)
            report.update(reconstruction='RECOVERED', graph='test-data.json')
        except Refusal as err:
            report.update(reconstruction=err.status, reason=str(err))
        if graph is not None:
            java = ['java', '-cp', opts.classpath, 'heapmapper.Main'] if opts.classpath else ['java', '-jar', str(opts.jar)]
            try:
                proc = subprocess.run(java + ['validate-graph', str(case/'test-data.json'), '--requirements',
                                      str(out/'requirements.json'), '--output-dir', str(case/'validation')], capture_output=True, timeout=60)
                validation = case/'validation/validation-report.json'
                if not validation.is_file(): raise ValueError(f'validate-graph failed: {proc.stderr[:500]!r}')
                result = json.loads(validation.read_bytes())
                report.update(representation=result['representation']['status'], task=result['task']['status'],
                              validation='validation/validation-report.json')
            except (OSError, ValueError, subprocess.TimeoutExpired) as err:
                report.update(representation='TECHNICAL_ERROR', reason=str(err))
        try:
            observation(report, opts.evidence, graph)
        except (OSError, ValueError, KeyError) as err:
            report.update(observation_error=str(err), execution={'status':'NOT_EVALUATED'})
        write(case/'adapter-report.json', report)
        summary.append(dict(test_id=name, report=f'{case.name}/adapter-report.json', reconstruction=report['reconstruction'],
                            representation=report['representation'], task=report['task'],
                            execution=report['execution']['status'], correspondence=report['input_correspondence']))
    write(out/'inventory.json', summary)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('tool', choices=['klee', 'utbot'])
    parser.add_argument('input', type=Path, help='KTest directory or one generated GoogleTest translation unit')
    parser.add_argument('--control', choices=CONTROLS, required=True)
    parser.add_argument('--abi', choices=[ABI], required=True)
    for option in ('source', 'requirements', 'output-dir'):
        parser.add_argument('--' + option, type=Path, required=True)
    parser.add_argument('--driver', type=Path)
    parser.add_argument('--evidence', type=Path, help='trusted per-test observation sidecars (optional)')
    parser.add_argument('--jar', type=Path, default=Path('target/heap-mapper-1.0.0-all.jar'))
    parser.add_argument('--classpath', help='compiled Java classpath instead of packaged JAR')
    run(parser.parse_args())
