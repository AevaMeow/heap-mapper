#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void inspect_first_scope(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current = head->next;
    (void)current->value;
}

void inspect_second_scope(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current;
    current = head;
    (void)current->value;
}

void inspect_nested_scope(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current = head->next;
    if (current != NULL) {
        Cell *current = head;
        (void)current->value;
    }
    (void)current;
}

void inspect_same_line_shadow(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current = head->next;
    if (current != NULL) { Cell *current = head; (void)current->value; }
    (void)current;
}
