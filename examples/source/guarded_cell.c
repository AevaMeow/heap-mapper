#include <stddef.h>
#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_guarded(Cell *head) {
    if (head == NULL)
        return;

    if (head->next == NULL)
        return;

    if (head->value != 7)
        return;

    printf("%d", head->value);
}
