#include <stddef.h>
#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_unsat(Cell *head) {
    if (head == NULL)
        return;

    if (head != NULL)
        return;

    printf("%d", head->value);
}
