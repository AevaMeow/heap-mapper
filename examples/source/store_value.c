#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_store_value(Cell *head) {
    if (head == NULL) {
        return;
    }

    head->value = 7;
    (void)head->value;
}
