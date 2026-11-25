#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    if (head == NULL) return;
    printf("%d", head->value);
}
