package com.sujistudy.image;

import java.util.List;

public record ImageDescription(String summary, List<String> keyElements, List<String> relatedPoints, String model) {}
