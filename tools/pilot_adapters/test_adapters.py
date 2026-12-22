"""Synthetic unit inputs only; real generator fixtures are exercised by PilotAdaptersSpec."""
import struct
import unittest

import google_test
import ktest
from domain import CONTROLS, Refusal
from observe import observed_graph


def encoded(index):
    def n(i): return struct.pack('>I', i)
    def blob(b): return n(len(b)) + b
    return (b'KTEST' + n(3) + n(0)*3 + n(2) + blob(b'indices') + blob(bytes(index))
            + blob(b'values') + blob(struct.pack('<ii', -7, 42)))


def ut(prefix, call='&h'):
    source = f'TEST(regression, control) {{ {prefix} inspect_doubly_list({call}); }}'
    return google_test.decode(list(google_test.cases(source))[0][1], CONTROLS['inspect_doubly_list'])


class RecoveryTests(unittest.TestCase):
    h = 'struct DNode h = {.key=-7,.next=NULL,.prev=nullptr};'

    def test_driver_links_are_identity_not_copies(self):
        g = ktest.decode(encoded([2, 2, 1, 0, 1]), CONTROLS['inspect_doubly_list'])
        self.assertEqual(len(g['objects']), 2)
        self.assertEqual(g['objects'][0]['pointers'], {'next':'slot2','prev':'slot2'})
        self.assertEqual(g['objects'][1]['pointers'], {'next':'slot1','prev':None})
        self.assertEqual(g['objects'][0]['integers']['key'], -7)

    def test_null_and_unreachable_slots(self):
        c = CONTROLS['guarded_cell']
        self.assertEqual(ktest.decode(encoded([1, 2, 0]), c)['objects'], [])
        self.assertEqual([o['id'] for o in ktest.decode(encoded([1, 2, 1]), c)['objects']], ['slot1'])

    def test_bad_index_truncation_and_wrong_driver_layout(self):
        for data, status in [(encoded([3,0,1]), 'INVALID'), (encoded([0,0,0])[:-1], 'NOT_EVALUATED'),
                             (encoded([1,2,1,2,1]), 'NOT_EVALUATED')]:
            with self.assertRaises(Refusal) as e: ktest.decode(data, CONTROLS['guarded_cell'])
            self.assertEqual(e.exception.status, status)

    def test_ordered_aliases_actual_argument_and_reassignment(self):
        g = ut(self.h + self.h.replace(' h ', ' b ') + 'h.next=&b; h.prev=&b; b.prev=&h; b.next=&b;', '&b')
        self.assertEqual(g['root'], 'b')
        self.assertEqual(len(g['objects']), 2)
        self.assertEqual(g['objects'][1]['pointers'], {'next':'b','prev':'b'})
        self.assertEqual(ut(self.h+'h.next=(struct DNode*)0x8; h.next=nullptr;')['objects'][0]['pointers']['next'], None)

    def test_unknown_is_not_null_and_one_past_is_not_unknown(self):
        for rhs, status in [('(struct DNode*)0x8','NOT_EVALUATED'), ('&h+1','INVALID'), ('build()', 'UNSUPPORTED')]:
            with self.assertRaises(Refusal) as e: ut(self.h+'h.next='+rhs+';')
            self.assertEqual(e.exception.status, status)
        self.assertEqual(ut(self.h+'h.next=(struct DNode*)0x8;', 'NULL')['objects'], [])

    def test_uninterpreted_code_never_skipped_before_call(self):
        for prefix in [self.h+' mutate(&h);', self.h+' if(false) ', self.h.replace(',.prev=nullptr', '')]:
            with self.assertRaises(Refusal): ut(prefix)
        self.assertEqual(list(google_test.cases('/* TEST(fake, t) {} */ TEST_F(S, t) {}')), [('S.t', None)])
        self.assertEqual(list(google_test.cases('#if 0\nTEST(S, t) {}\n#endif')), [('S.t', None)])

    def test_observer_uses_registered_slot_addresses(self):
        c = CONTROLS['guarded_cell']
        g = observed_graph(c, 'HM_ROOT 2\nHM_SLOT 1 77 0\nHM_SLOT 2 -1 2\n')
        self.assertEqual(g['objects'], [dict(id='slot2',type='Cell',integers={'value':-1},pointers={'next':'slot2'})])
        with self.assertRaises(ValueError): observed_graph(c, 'HM_ROOT -1\nHM_SLOT 1 77 0\nHM_SLOT 2 -1 2\n')


if __name__ == '__main__': unittest.main()
