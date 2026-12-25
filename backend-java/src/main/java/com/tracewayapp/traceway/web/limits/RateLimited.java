package com.tracewayapp.traceway.web.limits;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * How often one client may call an endpoint. One more call answers 429 with {@code Retry-After}, before the body is read or
 * a credential looked up; a limit per user comes after that.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimited {
    enum Client { ADDRESS, USER }

    int calls();

    int minutes() default 1;

    Client by() default Client.ADDRESS;
}
