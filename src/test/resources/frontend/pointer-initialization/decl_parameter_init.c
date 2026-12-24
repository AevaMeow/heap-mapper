#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_parameter_init(Cell *head) {
    if (head == NULL) {
        return;
    }

    Cell *alias = head;
    Cell *copy = alias;
    (void)copy->value;
}
