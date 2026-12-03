struct CppCell {
    int value;
    CppCell *next;
};
static void touch(int) {}
void inspect_cpp_nullptr(CppCell *head) {
    if (head == nullptr) {
        return;
    }
    touch(head->value);
}
