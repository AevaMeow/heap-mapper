#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_static_local(Cell *head) {
    static Cell *cached;
    if (head == NULL) {
        return;
    }

    cached = head->next;
    if (cached == NULL) {
        return;
    }
    (void)cached->value;
}
