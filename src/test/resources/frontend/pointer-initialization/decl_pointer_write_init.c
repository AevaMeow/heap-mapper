#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

static void set(Cell **slot, Cell *value) {
    *slot = value;
}

void inspect_pointer_write_init(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current;
    Cell **slot = &current;
    set(slot, head);
    (void)current->value;
}
