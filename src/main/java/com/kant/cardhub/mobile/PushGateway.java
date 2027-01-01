package com.kant.cardhub.mobile;

import java.util.Map;

public interface PushGateway {
    enum Result { SENT, UNREGISTERED, RETRY, REJECTED }
    Result send(String token,Map<String,String> data);
}
