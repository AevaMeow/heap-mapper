typedef struct HeaderCell {
    int value;
} HeaderCell;

static int inspect_header(HeaderCell *head) {
    return head->value;
}
