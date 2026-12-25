#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

static void set(Cell **slot, Cell *value) {
    *slot = value;
}

void inspect_pointer_write(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current;
    set(&current, head);
    (void)current->value;
}
