"""Contracts of the four frozen pilot controls, independent of generator outcomes."""
from collections import deque
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path


@dataclass(frozen=True)
class Control:
    function: str
    type: str
    scalar: str
    links: tuple
    driver: str
    source: str


CELL_DRIVER = '727683abc0a6d7f5dbc8f9d43ac71e93bcc0a055d382ab963fee5b0613411105'
ABI = 'x86_64-linux-lp64-le'
CONTROLS = {
    'guarded_cell': Control('inspect_guarded', 'Cell', 'value', ('next',), CELL_DRIVER,
                            '10be94a024588863a1330ef1e180c5c55a17d0404343c84b26907a3fe723fe56'),
    'cpp_nullptr': Control('inspect_cpp_nullptr', 'CppCell', 'value', ('next',), CELL_DRIVER,
                           '1e5dbfb81d4378507aa9cfb961dce8809c2a03271e0ec9aa22da9af196ef3bca'),
    'guarded_chain': Control('inspect_chain', 'Cell', 'value', ('next',),
                             'a0b4446584574669bf973ca526f23e0ec2945e655e8e4be1e5b129f53ea834d3',
                             '186609d57fd3e53e2f8f3cdab15ae804304d1d6068542a14a09d8d5fa148e3b7'),
    'inspect_doubly_list': Control('inspect_doubly_list', 'DNode', 'key', ('next', 'prev'),
                                  '753b0c89bf399e267d60f83b5d7ac1d9ef762a2b01ef7e47591592bdb54898e3',
                                  'b7e5fb9fee1fd266bc3b19b9e5e24a3393ac4c76b842bf19895d532c9343c854'),
}


def digest(path):
    return sha256(Path(path).read_bytes()).hexdigest()


class Refusal(ValueError):
    def __init__(self, status, reason):
        super().__init__(reason)
        self.status = status


@dataclass(frozen=True)
class Unresolved:
    status: str
    reason: str


def project(c, root, storage):
    """Project only after all assignments. No allocation or pointer chasing in native memory."""
    todo, seen, vertices = deque([root]), set(), []
    while todo:
        ref = todo.popleft()
        if isinstance(ref, Unresolved):
            raise Refusal(ref.status, ref.reason)
        if ref is None or ref in seen:
            continue
        if ref not in storage:
            raise Refusal('NOT_EVALUATED', f'no known live object for {ref}')
        seen.add(ref)
        value, links = storage[ref]
        vertices.append(dict(id=ref, type=c.type, integers={c.scalar: value}, pointers=links.copy()))
        todo.extend(links.values())
    fields = [dict(name=c.scalar, kind='INT', target=None)]
    fields.extend(dict(name=k, kind='POINTER', target=c.type) for k in c.links)
    return dict(root_variable='head', root=root, structure=dict(name=c.type, fields=fields), objects=vertices)
