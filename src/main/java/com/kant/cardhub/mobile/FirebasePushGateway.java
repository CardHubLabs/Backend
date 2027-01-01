package com.kant.cardhub.mobile;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.ServiceAccountCredentials;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnExpression("${cardhub.worker.enabled:false} and ${cardhub.push.enabled:false}")
public class FirebasePushGateway implements PushGateway {
    private final GoogleCredentials credentials;
    private final RestClient http;
    private final ObjectMapper json;
    private final String endpoint;

    public FirebasePushGateway(@Value("${FCM_PROJECT_ID}") String project,
                               @Value("${GOOGLE_APPLICATION_CREDENTIALS}") String file,ObjectMapper json) throws IOException {
        if(!project.matches("[a-z][a-z0-9-]{4,28}[a-z0-9]")) throw new IllegalArgumentException("FCM_PROJECT_ID");
        try(var in=Files.newInputStream(Path.of(file))) {
            var service=ServiceAccountCredentials.fromStream(in);
            if(!project.equals(service.getProjectId())) throw new IllegalArgumentException("FCM project mismatch");
            credentials=service.createScoped(List.of("https://www.googleapis.com/auth/firebase.messaging"));
        }
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(6000);
        http=RestClient.builder().requestFactory(factory).build();
        endpoint="https://fcm.googleapis.com/v1/projects/"+project+"/messages:send";
        this.json=json;
    }

    @Override public Result send(String token,Map<String,String> data) {
        try {
            credentials.refreshIfExpired();
            var message=Map.of("token",token,"data",data,
                "notification",Map.of("title","Foil","body","새 알림을 확인해 주세요."),
                "android",Map.of("notification",Map.of("tag",data.get("notificationId"))),
                "apns",Map.of("headers",Map.of("apns-collapse-id",data.get("notificationId"))));
            http.post().uri(endpoint).headers(h->h.setBearerAuth(credentials.getAccessToken().getTokenValue()))
                    .body(Map.of("message",message)).retrieve().toBodilessEntity();
            return Result.SENT;
        } catch(RestClientResponseException ex) {
            if(ex.getStatusCode().value()==404) {
                var details=json.readTree(ex.getResponseBodyAsByteArray()).path("error").path("details");
                for(var entry:details) if("UNREGISTERED".equals(entry.path("errorCode").asString())) return Result.UNREGISTERED;
            }
            return ex.getStatusCode().value()==400?Result.REJECTED:Result.RETRY;
        } catch(IOException | RestClientException ex) { return Result.RETRY; }
    }
}
