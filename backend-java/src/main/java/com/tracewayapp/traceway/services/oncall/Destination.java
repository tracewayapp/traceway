package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.accounts.User;
import com.tracewayapp.traceway.models.oncall.UserContactMethod;
import com.tracewayapp.traceway.services.notifications.SmsAdapter;
import com.tracewayapp.traceway.util.Quoting;
import java.util.List;
import java.util.Optional;

/**
 * Where a message to a person goes.
 *
 * @param type        the adapter that sends it
 * @param description how the delivery log of a page calls it, which every reader of the project sees
 */
record Destination(String type, RawJson config, String description) {
    private record Recipients(List<String> recipients) {}

    /** Empty, and reported, for a method of a type the server does not know. */
    static Optional<Destination> of(User user, UserContactMethod method) {
        return switch (method.methodType()) {
            case UserContactMethod.EMAIL -> {
                String address = method.emailAddress();
                yield Optional.of(address.isEmpty() ? account(user) : email(address, mask(address)));
            }
            case UserContactMethod.SMS -> {
                String number = method.phoneNumber();
                yield Optional.of(new Destination(method.methodType(), method.config(),
                        number.isEmpty() ? "sms" : SmsAdapter.mask(number) + " (sms)"));
            }
            case UserContactMethod.SLACK, UserContactMethod.PUSHOVER, UserContactMethod.TELEGRAM -> Optional.of(
                    new Destination(method.methodType(), method.config(), user.name() + " (" + method.methodType() + ")"));
            default -> {
                Log.error("user " + user.id() + " has a contact method of unsupported type " + Quoting.quote(method.methodType()),
                        null);
                yield Optional.empty();
            }
        };
    }

    /** The email address the user signs in with. */
    static Destination account(User user) {
        return email(user.email(), user.email());
    }

    private static Destination email(String address, String shown) {
        return new Destination(UserContactMethod.EMAIL, RawJson.of(new Recipients(List.of(address))), shown + " (email)");
    }

    static String mask(String email) {
        int at = email.lastIndexOf('@');
        return at <= 0 ? email : email.charAt(0) + "***" + email.substring(at);
    }
}
