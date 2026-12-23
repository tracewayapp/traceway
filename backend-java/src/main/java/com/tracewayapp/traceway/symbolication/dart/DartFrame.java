package com.tracewayapp.traceway.symbolication.dart;

/**
 * A frame of an obfuscated Dart stack trace.
 *
 * @param isVm whether the offset is relative to the instructions of the VM, not to those of the app
 */
record DartFrame(boolean isVm, long offset) {
    String unresolved() {
        return (isVm ? DartSymbols.VM_SYMBOL : DartSymbols.ISOLATE_SYMBOL) + "+" + Long.toHexString(offset);
    }
}
