#include <stddef.h>

typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

void fmt_same_line(Cell *head) {
    Cell *second = head->next;
    (void)second->value;
}

void fmt_multiline_pointer_first(Cell *head) {
    Cell *
        second = head->next;
    (void)second->value;
}

void fmt_multiline_initializer_below(Cell *head) {
    Cell *second =
        head->next;
    (void)second->value;
}

void fmt_assign_on_next_line(Cell *head) {
    Cell *second;
    second = head->next;
    (void)second->value;
}

void fmt_assign_on_same_line(Cell *head) {
    Cell *second; second = head->next;
    (void)second->value;
}

void fmt_several_declarators(Cell *head) {
    Cell *first = head, *second = first->next, *third;
    third = second;
    (void)third->value;
}

void fmt_extra_spaces(Cell *head) {
    Cell   *   second   =   head -> next ;
    (void)second->value;
}

void fmt_comments_inside(Cell *head) {
    Cell /* storage */ * /* pointer */ second /* name */ = /* init */ head->next /* end */ ;
    (void)second->value;
}
