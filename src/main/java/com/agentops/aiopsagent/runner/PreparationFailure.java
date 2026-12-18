package com.agentops.aiopsagent.runner;

public final class PreparationFailure extends RuntimeException {
    private final String code;
    public PreparationFailure(String code) { super(code); this.code = code; }
    public String code() { return code; }
}
