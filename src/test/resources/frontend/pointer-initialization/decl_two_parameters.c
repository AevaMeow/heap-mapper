#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_two_parameters(Cell *head, Cell *other) {
    if (head->next == other) {
        (void)other->value;
    }
}
