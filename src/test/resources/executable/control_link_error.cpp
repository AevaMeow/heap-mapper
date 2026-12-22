struct ReportCell {
    int value;
    ReportCell *next;
};

// Declaration is sufficient for AST and object compilation, but not linking.
void report_control_value(int);

void inspect_control(ReportCell *root) {
    if (root == nullptr) {
        return;
    }
    report_control_value(root->value);
}
