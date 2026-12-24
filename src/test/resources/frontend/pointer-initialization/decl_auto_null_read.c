#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_auto_null_read(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current = NULL;
    if (current != NULL) {
        (void)current->value;
    }
    (void)head;
}
