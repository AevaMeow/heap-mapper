#include <stdlib.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

int main(void) {
    Cell *third = (Cell *)malloc(sizeof(Cell));
    Cell *second = (Cell *)malloc(sizeof(Cell));
    Cell *head = (Cell *)malloc(sizeof(Cell));
    if (third == NULL || second == NULL || head == NULL) return 2;
    third->value = 3; third->next = NULL;
    second->value = 2; second->next = third;
    head->value = 1; head->next = second;
    head = 0;
    second = 0;
    third = 0;
    return 0;
}
