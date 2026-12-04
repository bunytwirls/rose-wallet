package com.mfs.wallet.notification;

import java.util.List;

import com.mfs.wallet.identity.IdentityTokens;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class NotificationController {
    private final Notifications notifications;
    private final IdentityTokens tokens;

    NotificationController(Notifications notifications, IdentityTokens tokens) {
        this.notifications = notifications;
        this.tokens = tokens;
    }

    @GetMapping("/api/v1/notifications")
    List<Notifications.Notification> feed(@RequestHeader(name = "Authorization", required = false) String bearer) {
        return notifications.feed(tokens.subject(bearer));
    }
}
