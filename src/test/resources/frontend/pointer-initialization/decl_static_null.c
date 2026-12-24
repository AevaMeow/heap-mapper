#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_static_null(Cell *head) {
    if (head == NULL) {
        return;
    }
    static Cell *preset = NULL;
    if (preset != NULL) {
        (void)preset->value;
    }
    (void)head;
}
