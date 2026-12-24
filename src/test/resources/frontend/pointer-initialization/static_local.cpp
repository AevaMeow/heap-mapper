struct CppCell {
    int value;
    CppCell *next;
};

void inspect_cpp_static_local(CppCell *head) {
    if (head == nullptr) {
        return;
    }
    static CppCell *saved = head;
    (void)saved->value;
}
