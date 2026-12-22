package com.example.caregap.domain;

/** outcome: inserted | replaced | stale | conflict */
public record MergeResult(MemberData member, String outcome) {}
