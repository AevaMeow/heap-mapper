#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void unread_field(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell local;
    local.value = 1;
    Cell *current = &local;
    Cell *next = current->next;
    (void)next->value;
}
