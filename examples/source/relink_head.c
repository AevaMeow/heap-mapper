#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_relink(Cell *head) {
    if (head == NULL) {
        return;
    }

    head->next = head;
    Cell *second = head->next;
    (void)second->value;
}
