#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_local_reassign(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current = head->next;
    current = head;
    (void)current->value;
}
