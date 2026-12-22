#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_store_alias(Cell *head) {
    if (head == NULL) {
        return;
    }
    if (head->next == NULL) {
        return;
    }

    Cell *node = head->next;
    node->value = 3;
    Cell *again = head->next;
    (void)again->value;
}
