#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

typedef Cell *CellPtr;

void inspect_typedef(Cell *head) {
    if (head == NULL) {
        return;
    }
    CellPtr alias = head->next;
    (void)alias->value;
}
