#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_null_init(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current = NULL;
    current = head;
    if (current == NULL) {
        return;
    }
    (void)current->value;
}
