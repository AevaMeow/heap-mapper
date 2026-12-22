struct CompileCell {
    int value;
    CompileCell *next;
};

static void observe(int) {}

void inspect_compile(CompileCell *root) {
    if (root == nullptr) return;
    observe(root->value);
}

// Valid standalone source; including it in the harness defines main twice.
int main() { return 0; }
