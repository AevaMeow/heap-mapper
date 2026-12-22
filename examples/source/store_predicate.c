#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_store_predicate(Cell *head) {
    if (head == NULL) {
        return;
    }

    head->value = 7;
    if (head->value != 7) {
        return;
    }
    (void)head->next;
}
