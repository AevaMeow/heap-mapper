package heapmapper

import heapmapper.model.PointerValue
import spock.lang.Specification

class PointerValueSpec extends Specification {

    def "a pointer value has exactly four distinct states"() {
        given:
        def permitted = PointerValue.class.permittedSubclasses as List
        def states = permitted.collect { it.getSimpleName() }.toSet()

        expect:
        states == ["NullPtr", "KnownPtr", "UnknownPtr", "UninitializedPtr"] as Set
    }

    def "#firstType is distinguishable from #secondType"() {
        expect:
        first != second
        first.getClass() != second.getClass()

        where:
        first                         | firstType           | second                         | secondType
        new PointerValue.NullPtr()    | "NULL"              | new PointerValue.UnknownPtr() | "unknown"
        new PointerValue.NullPtr()    | "NULL"              | new PointerValue.UninitializedPtr() | "uninitialized"
        new PointerValue.UnknownPtr() | "unknown"           | new PointerValue.UninitializedPtr() | "uninitialized"
        new PointerValue.KnownPtr(1)  | "known object"      | new PointerValue.NullPtr()    | "NULL"
        new PointerValue.KnownPtr(1)  | "known object"      | new PointerValue.UnknownPtr() | "unknown"
        new PointerValue.KnownPtr(1)  | "known object"      | new PointerValue.UninitializedPtr() | "uninitialized"
    }

    def "a known pointer is identified by its pseudo-address"() {
        expect:
        new PointerValue.KnownPtr(1) == new PointerValue.KnownPtr(1)
        new PointerValue.KnownPtr(1) != new PointerValue.KnownPtr(2)

        and:
        new PointerValue.NullPtr() == new PointerValue.NullPtr()
        new PointerValue.UnknownPtr() == new PointerValue.UnknownPtr()
        new PointerValue.UninitializedPtr() == new PointerValue.UninitializedPtr()
    }

    def "a copied pointer value keeps its state"() {
        given:
        def source = [
            new PointerValue.NullPtr(),
            new PointerValue.KnownPtr(7),
            new PointerValue.UnknownPtr(),
            new PointerValue.UninitializedPtr()
        ]

        expect:
        source.collect { it } == source
        source.collect { it.getClass() } == [
            PointerValue.NullPtr, PointerValue.KnownPtr,
            PointerValue.UnknownPtr, PointerValue.UninitializedPtr]
    }
}
