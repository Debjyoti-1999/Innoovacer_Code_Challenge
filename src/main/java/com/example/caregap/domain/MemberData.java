package com.example.caregap.domain;

import java.util.ArrayList;
import java.util.List;

/** Golden member record plus the denormalised summary fields. Plain mutable holder. */
public final class MemberData {
    public String memberId, firstName, lastName, sex, preferredLanguage, phone, careManager, careManagerNorm;
    public Integer birthYear;
    public String riskLevel;
    public int riskRank;
    public List<String> sourceOpenGaps = new ArrayList<>();
    public String lastContactAt, lastContactOutcome, deceasedDate, snapshotDate, eventTs, payloadHash;
    public boolean prefPhone, prefSms, doNotContact;
    public List<String> mergeFlags = new ArrayList<>();
    // summary
    public List<String> effectiveGaps = new ArrayList<>(), closedGaps = new ArrayList<>(),
            suppressionReasons = new ArrayList<>(), warnings = new ArrayList<>();
    public int gapCount;
    public boolean suppressed, contactable;
    public String lastClaimReceived;

    public MemberData copy() {
        MemberData c = new MemberData();
        c.memberId = memberId; c.firstName = firstName; c.lastName = lastName; c.sex = sex;
        c.preferredLanguage = preferredLanguage; c.phone = phone; c.careManager = careManager;
        c.careManagerNorm = careManagerNorm; c.birthYear = birthYear; c.riskLevel = riskLevel;
        c.riskRank = riskRank; c.sourceOpenGaps = new ArrayList<>(sourceOpenGaps);
        c.lastContactAt = lastContactAt; c.lastContactOutcome = lastContactOutcome;
        c.deceasedDate = deceasedDate; c.snapshotDate = snapshotDate; c.eventTs = eventTs;
        c.payloadHash = payloadHash; c.prefPhone = prefPhone; c.prefSms = prefSms;
        c.doNotContact = doNotContact; c.mergeFlags = new ArrayList<>(mergeFlags);
        c.effectiveGaps = new ArrayList<>(effectiveGaps); c.closedGaps = new ArrayList<>(closedGaps);
        c.suppressionReasons = new ArrayList<>(suppressionReasons); c.warnings = new ArrayList<>(warnings);
        c.gapCount = gapCount; c.suppressed = suppressed; c.contactable = contactable;
        c.lastClaimReceived = lastClaimReceived;
        return c;
    }
}
