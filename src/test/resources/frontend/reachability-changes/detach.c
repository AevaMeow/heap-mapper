#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void detach(Cell *head) {
    if (head == NULL) return;
    Cell *second = head->next;
    if (second == NULL) return;
    Cell *third = second->next;
    if (third == NULL) return;
    second->next = NULL;
    (void)third->value;
}
