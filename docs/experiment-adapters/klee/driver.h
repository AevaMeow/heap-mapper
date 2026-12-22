#include <klee/klee.h>
#ifdef __cplusplus
#include "cpp_nullptr.cpp"
typedef CppCell Node;
#define TEST_FUNCTION inspect_cpp_nullptr
#else
#include "guarded_cell.c"
typedef Cell Node;
#define TEST_FUNCTION inspect_guarded
#endif
int main(void) {
    Node nodes[2];
    int scalar[2];
    unsigned char index[3];
    klee_make_symbolic(scalar, sizeof(scalar), "values");
    klee_make_symbolic(index, sizeof(index), "indices");
    for (unsigned i=0; i<3; ++i) klee_assume(index[i] <= 2);
    for (unsigned i=0; i<2; ++i) {
        nodes[i].value=scalar[i];
        nodes[i].next=index[i] ? &nodes[index[i]-1] : 0;
    }
    TEST_FUNCTION(index[2] ? &nodes[index[2]-1] : 0);
    return 0;
}
