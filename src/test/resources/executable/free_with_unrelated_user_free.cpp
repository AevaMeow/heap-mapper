#include <stdlib.h>

struct Cell {
    int value;
    Cell *next;
};

namespace custom {
void free(void *pointer) {
    (void) pointer;
}
}

void inspect(Cell *head) {
    ::free(head);
}
