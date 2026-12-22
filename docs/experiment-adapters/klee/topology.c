#include <klee/klee.h>
#include "inspect_doubly_list.c"
int main(void) {
    DNode nodes[2];
    int scalar[2];
    unsigned char index[5];
    klee_make_symbolic(scalar, sizeof(scalar), "values");
    klee_make_symbolic(index, sizeof(index), "indices");
    for (unsigned i=0; i<5; ++i) klee_assume(index[i] <= 2);
    for (unsigned i=0; i<2; ++i) {
        nodes[i].key=scalar[i];
        nodes[i].next=index[2*i] ? &nodes[index[2*i]-1] : 0;
        nodes[i].prev=index[2*i+1] ? &nodes[index[2*i+1]-1] : 0;
    }
    inspect_doubly_list(index[4] ? &nodes[index[4]-1] : 0);
    return 0;
}
