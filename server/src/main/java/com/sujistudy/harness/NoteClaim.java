package com.sujistudy.harness;

import java.util.List;
import java.util.Map;

public record NoteClaim(String section, String point, String conclusion, List<Map<String, String>> evidence) {}
