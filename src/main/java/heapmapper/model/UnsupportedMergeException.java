package heapmapper.model;

public final class UnsupportedMergeException extends IllegalArgumentException {

    private final int firstAddress;
    private final int secondAddress;
    private final Integer operationIndex;

    public UnsupportedMergeException(int firstAddress, int secondAddress) {
        this(firstAddress, secondAddress, null);
    }

    private UnsupportedMergeException(
            int firstAddress, int secondAddress, Integer operationIndex) {
        super("equality needs a merge of two established objects, which is not "
                + "supported: addresses " + firstAddress + " and " + secondAddress);
        this.firstAddress = firstAddress;
        this.secondAddress = secondAddress;
        this.operationIndex = operationIndex;
    }

    public int firstAddress() {
        return firstAddress;
    }

    public int secondAddress() {
        return secondAddress;
    }

    public Integer operationIndex() {
        return operationIndex;
    }

    public UnsupportedMergeException atOperation(int index) {
        return operationIndex == null
                ? new UnsupportedMergeException(firstAddress, secondAddress, index)
                : this;
    }
}
