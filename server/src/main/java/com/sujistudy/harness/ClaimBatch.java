package com.sujistudy.harness;

import java.util.List;

public record ClaimBatch(String id, List<NoteClaim> claims, String status) {}
