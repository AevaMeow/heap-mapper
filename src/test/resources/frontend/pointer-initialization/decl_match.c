#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

/* Комментарий на русском языке перед функцией */
void inspect_static_first(Cell *head) {
    if (head == NULL) {
        return;
    }
    static Cell *current;
    current = head;
    (void)current->value;
}

void inspect_automatic_same_name(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current;
    current = head;
    (void)current->value;
}

void inspect_repeated_name(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *first = head, *second = first->next, *third; third = second;
    (void)third->value;
}

void inspect_nested_lines(Cell *head) {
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

void inspect_utf8_columns(Cell *head) {
    if (head == NULL) { /* пустой список */ return; }
    Cell /* тип */ *current = head->next;  /* текущий узел */
    static Cell *cached;                    /* кэш */
    cached = current;
    current = head;
    (void)current->value;
}

void inspect_utf8_shadow_line(Cell *head) {
    if (head == NULL) {
        return;
    }
    Cell *current = head->next;
    if (current != NULL) { /* внутренний, длинный комментарий */ static Cell *current; current = head; (void)current->value; }
    (void)current;
}
