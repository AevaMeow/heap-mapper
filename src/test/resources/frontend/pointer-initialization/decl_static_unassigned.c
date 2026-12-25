#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_static_unassigned(Cell *head) {
    if (head == NULL) {
        return;
    }
    static Cell *cached;
    if (cached != NULL) {
        (void)cached->value;
    }
    (void)head;
}
