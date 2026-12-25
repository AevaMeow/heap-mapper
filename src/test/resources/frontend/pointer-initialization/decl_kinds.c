#include <stddef.h>


typedef struct Cell {
    int value;
    struct Cell *next;
} Cell;

typedef Cell *CellPtr;

static Cell *file_scope_pointer;

static void helper(Cell *p) {
    (void)p;
}

void inspect_decls(Cell *head, int count) {
    static Cell *cached;
    static Cell *preset = NULL;
    static Cell *zeroed = 0;
    Cell *automatic;
    Cell *from_param = head;
    Cell *from_field = head->next;
    CellPtr via_typedef = head->next;
    register Cell *in_register;
    extern Cell *file_scope_pointer;
    static Cell *multiline
        = NULL;
    Cell
        *type_first = head;
    Cell *first = head, *second = first->next, *third;
    if (head != NULL) {
        Cell *nested = head->next;
        (void)nested;
        {
            Cell *nested = head;
            (void)nested;
        }
    }
    third = second;
    (void)automatic;
    (void)from_param;
    (void)from_field;
    (void)via_typedef;
    (void)in_register;
    (void)multiline;
    (void)type_first;
    (void)third;
    (void)cached;
    (void)preset;
    (void)zeroed;
    (void)file_scope_pointer;
    (void)count;
    helper(head);
}

void other_function(Cell *head) {
    Cell *automatic;
    automatic = head;
    (void)automatic;
}
