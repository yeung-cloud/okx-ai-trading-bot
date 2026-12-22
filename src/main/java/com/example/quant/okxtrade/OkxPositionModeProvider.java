package com.example.quant.okxtrade;

public interface OkxPositionModeProvider {
    OkxPositionMode positionMode();

    default OkxPositionMode positionModeForClose(String observedSide, String direction) {
        return positionMode();
    }
}
