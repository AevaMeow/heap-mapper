#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

static void set(Cell **slot, Cell *value) {
    *slot = value;
}

void inspect_builtin_address(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current;
    set(__builtin_addressof(current), head);
    (void)current->value;
}
