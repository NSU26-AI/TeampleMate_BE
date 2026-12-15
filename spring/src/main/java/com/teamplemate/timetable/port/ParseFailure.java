package com.teamplemate.timetable.port;

public final class ParseFailure extends RuntimeException {
    public enum Code { EXTRACTION_FAILED, NO_VALID_CONTENT, DEPENDENCY_UNAVAILABLE }
    private final Code code;
    public ParseFailure(Code code) { super(code.name()); this.code = code; }
    public String code() { return code.name(); }
}
