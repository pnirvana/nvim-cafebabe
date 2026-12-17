package com.acme;

import org.apache.commons.lang3.StringUtils;

public class Shop {
    public String label(String item) {
        return StringUtils.upperCase(item);
    }
}
