#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void reassign(Cell *head) {
    if (head == NULL) return;
    Cell local;
    local.next = head;
    Cell *current = &local;
    current = head;
    current = &local;
    current->value = 3;
    (void)current->next;
}
