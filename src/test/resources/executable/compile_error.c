#include <stdio.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void missing_dependency(void);

void inspect(Cell *head) {
    missing_dependency();
    printf("%d", head->value);
}
