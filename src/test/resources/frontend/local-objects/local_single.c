#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void process(Cell *head) {
    if (head == NULL) return;
    Cell local;
    local.value = 42;
    local.next = head;
    Cell *current = &local;
    Cell *next = current->next;
    next->value = 10;
    (void)next->value;
}
