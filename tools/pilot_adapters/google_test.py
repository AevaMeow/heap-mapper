"""Fail-closed interpreter for the straight-line pre-call grammar emitted by UTBotCpp 2024.3.0."""
import re
from domain import Refusal, Unresolved, project


ID = r'[A-Za-z_]\w*'
# Tokenize literals/comments as units so a commented call cannot become evidence.
TOKEN = re.compile(r'''//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[A-Za-z_]\w*|0[xX][\da-fA-F]+|\d+|\S''', re.ASCII)


def cases(source):
    # Do not silently interpret inactive branches or rewrite input tokens via macros.
    unsupported_pp = any(not re.fullmatch(r'\s*#\s*(?:include\s+"[\w./]+"|pragma\s+(?:region\s+\w+|endregion))\s*', line)
                         for line in source.splitlines() if line.lstrip().startswith('#'))
    tokens = [m.group() for m in TOKEN.finditer(source) if not m.group().startswith(('//', '/*'))]
    starts = [i for i, t in enumerate(tokens) if t in ('TEST', 'TEST_F', 'TEST_P', 'TYPED_TEST', 'TYPED_TEST_P')]
    for ordinal, (i, end) in enumerate(zip(starts, starts[1:] + [len(tokens)]), 1):
        unit = tokens[i:end]
        if (len(unit) < 7 or unit[1] != '(' or unit[3] != ',' or unit[5:7] != [')', '{']
                or not all(re.fullmatch(ID, unit[k], re.ASCII) for k in (2, 4))):
            yield f'unparsed-{ordinal}', None
        else:
            yield unit[2] + '.' + unit[4], unit[7:] if unit[0] == 'TEST' and not unsupported_pp else None


def decode(tokens, c):
    if tokens is None:
        raise Refusal('UNSUPPORTED', 'not an ordinary named TEST')
    pos, storage = 0, {}

    def pop():
        nonlocal pos
        if pos >= len(tokens): raise Refusal('UNSUPPORTED', 'incomplete pre-call sequence')
        pos += 1
        return tokens[pos-1]

    def expect(word):
        if pop() != word: raise Refusal('UNSUPPORTED', f'expected {word} in pre-call prefix')

    def accept(word):
        if tokens[pos:pos+1] == [word]:
            pop(); return True
        return False

    def pointer():
        if accept('('):
            accept('struct'); expect(c.type); expect('*'); expect(')')
        if accept('&'):
            name = pop()
            if name not in storage: raise Refusal('NOT_EVALUATED', f'unresolved declaration {name}')
            if accept('+'):
                expect('1')
                return Unresolved('INVALID', f'one-past {name} is not a pointer to a live {c.type} object')
            return name
        raw = pop()
        if raw in ('NULL', 'nullptr', '0'): return None
        if re.fullmatch(r'0[xX][0-9a-fA-F]+|[1-9][0-9]*', raw):
            if int(raw, 0) == 0: return None
            return Unresolved('NOT_EVALUATED', f'integer pointer {raw} has no confirmed object identity')
        raise Refusal('UNSUPPORTED', f'unsupported pointer expression: {raw}')

    while True:
        first = pop()
        if first == c.function:
            expect('('); root = pointer(); expect(')'); expect(';')
            # Only one invocation per supported test. Do not select one of several calls.
            if c.function in tokens[pos:]: raise Refusal('UNSUPPORTED', 'multiple target mentions')
            return project(c, root, storage)
        if first == 'struct':
            expect(c.type); name = pop()
            if not re.fullmatch(ID, name, re.ASCII) or name in storage:
                raise Refusal('UNSUPPORTED', 'ambiguous declaration')
            expect('='); expect('{')
            fields = {}
            storage[name] = None  # declaration is in scope, including for self-references
            while not accept('}'):
                expect('.'); field = pop(); expect('=')
                if field in fields: raise Refusal('UNSUPPORTED', 'duplicate initializer')
                if field == c.scalar:
                    sign = -1 if accept('-') else 1
                    literal = pop()
                    if not re.fullmatch(r'0|[1-9][0-9]*', literal) or len(literal) > 10:
                        raise Refusal('UNSUPPORTED', 'expected signed decimal int initializer')
                    fields[field] = sign * int(literal)
                    if not -(2**31) <= fields[field] < 2**31: raise Refusal('UNSUPPORTED', 'out-of-range int conversion')
                elif field in c.links: fields[field] = pointer()
                else: raise Refusal('UNSUPPORTED', f'unknown initializer {field}')
                if not accept(','):
                    expect('}'); break
            expect(';')
            if set(fields) != {c.scalar, *c.links}: raise Refusal('NOT_EVALUATED', 'incomplete initializer')
            storage[name] = fields.pop(c.scalar), fields
        elif first in storage:
            expect('.'); field = pop(); expect('=')
            if field not in c.links: raise Refusal('UNSUPPORTED', 'not a direct pointer field assignment')
            storage[first][1][field] = pointer(); expect(';')
        else:
            raise Refusal('UNSUPPORTED', f'unsupported pre-call statement starting with {first}')
