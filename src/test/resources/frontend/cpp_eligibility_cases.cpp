struct EligibleCell {
    int value;
    EligibleCell *next;
};

void force_implicit_members() {
    EligibleCell first{};
    EligibleCell second(first);
    second = first;
}

void eligible(EligibleCell *root) {
    if (root == nullptr)
        return;
    (void)root->value;
}

class ClassCell {
public:
    int value;
    ClassCell *next;
};

struct ConstructorCell {
    int value;
    ConstructorCell *next;
    ConstructorCell() : value(0), next(nullptr) {}
};

struct DestructorCell {
    int value;
    DestructorCell *next;
    ~DestructorCell() {}
};

struct DefaultCell {
    int value = 0;
    DefaultCell *next;
};

struct BaseCell {
    int base;
};

struct DerivedCell : BaseCell {
    int value;
    DerivedCell *next;
};

struct VirtualCell {
    int value;
    VirtualCell *next;
    virtual void method() {}
};

struct PrivateCell {
private:
    int value;
public:
    PrivateCell *next;
};

struct MethodCell {
    int value;
    MethodCell *next;
    int read() const { return value; }
};

struct ConversionCell {
    int value;
    ConversionCell *next;
    operator int() const { return value; }
};

struct TemplateMethodCell {
    int value;
    TemplateMethodCell *next;
    template<typename T>
    T read() const { return static_cast<T>(value); }
};

struct ReferenceCell {
    int &value;
    ReferenceCell *next;
};

namespace std {
template<typename T>
struct unique_ptr {
    T *pointer;
};
}

struct SmartCell {
    int value;
    std::unique_ptr<SmartCell> next;
};

struct StaticCell {
    int value;
    StaticCell *next;
    static int count;
};

struct WrongFieldCell {
    double value;
    WrongFieldCell *next;
};

struct NoSelfCell {
    int value;
};

struct BitFieldCell {
    int value : 4;
    BitFieldCell *next;
};

void class_target(ClassCell *) {}
void constructor_target(ConstructorCell *) {}
void destructor_target(DestructorCell *) {}
void default_target(DefaultCell *) {}
void inheritance_target(DerivedCell *) {}
void virtual_target(VirtualCell *) {}
void private_target(PrivateCell *) {}
void method_record_target(MethodCell *) {}
void conversion_target(ConversionCell *) {}
void template_method_target(TemplateMethodCell *) {}
void reference_field_target(ReferenceCell *) {}
void smart_target(SmartCell *) {}
void static_target(StaticCell *) {}
void wrong_field_target(WrongFieldCell *) {}
void no_self_target(NoSelfCell *) {}
void bit_field_target(BitFieldCell *) {}

int wrong_return(EligibleCell *) { return 0; }
void wrong_parameters(EligibleCell *, int) {}
void reference_parameter(EligibleCell &) {}
void variadic_target(EligibleCell *, ...) {}
void overloaded(EligibleCell *) {}
void overloaded(int *) {}

namespace Nested {
void namespaced(EligibleCell *) {}
}

template<typename T>
void templated(T *) {}

struct FunctionOwner {
    void member(EligibleCell *) {}
};

void uses_new(EligibleCell *) {
    EligibleCell *created = new EligibleCell{};
    (void)created;
}

void uses_delete(EligibleCell *root) {
    delete root;
}

extern "C" void free(void *);

void uses_free(EligibleCell *root) {
    free(root);
}

struct Constructed {
    Constructed() {}
};

void constructs_object(EligibleCell *) {
    Constructed object;
}

void local_reference(EligibleCell *root) {
    EligibleCell &alias = *root;
    (void)alias;
}

void static_local_target(EligibleCell *root) {
    static EligibleCell *saved = root;
    (void)saved;
}

void automatic_local_target(EligibleCell *root) {
    EligibleCell *automatic = root->next;
    (void)automatic;
}
