#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_conditional_init(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current;
    if (head->next != NULL) {
        current = head->next;
    }
    if (current == NULL) {
        return;
    }
    (void)current->value;
}
