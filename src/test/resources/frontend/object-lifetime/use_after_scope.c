#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void after_scope(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *dangling = NULL;

    {
        Cell local;
        local.next = head;
        dangling = &local;
    }

    (void)dangling->next;
}
