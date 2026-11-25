#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect(Cell *head) {
    while (head != NULL) {}
    printf("%d", head->value);
}
