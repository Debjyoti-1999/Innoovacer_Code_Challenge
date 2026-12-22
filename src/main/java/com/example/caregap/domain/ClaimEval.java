package com.example.caregap.domain;

/** status: applied | informational | redundant | review | orphan */
public record ClaimEval(String status, String reason) {}
