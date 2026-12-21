#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_local_conditional(Cell *head) {
    Cell *current = NULL;
    if (head != NULL) {
        current = head->next;
    }
    if (current == NULL) {
        return;
    }

    (void)current->value;
}
