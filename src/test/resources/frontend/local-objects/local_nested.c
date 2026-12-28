#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void nested(Cell *head) {
    if (head == NULL) return;
    Cell *second = NULL;
    {
        Cell local;
        local.next = head;
        second = local.next;
    }
    (void)second->value;
}
