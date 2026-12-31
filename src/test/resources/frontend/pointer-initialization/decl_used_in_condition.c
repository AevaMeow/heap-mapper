#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_used_in_condition(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *current;
    if (current == NULL) {
        return;
    }
    (void)head->next;
}
