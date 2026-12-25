package com.tracewayapp.traceway.validation;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The longest a text or a JSON document may be in UTF-8, which is how the limits of the API count. */
@Constraint(validatedBy = {MaxBytes.OfText.class, MaxBytes.OfDocument.class})
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface MaxBytes {
    int value();

    String message();

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    class OfText implements ConstraintValidator<MaxBytes, String> {
        private int max;

        @Override
        public void initialize(MaxBytes limit) {
            max = limit.value();
        }

        @Override
        public boolean isValid(String text, ConstraintValidatorContext context) {
            return text == null || Strings.utf8Length(text) <= max;
        }
    }

    class OfDocument implements ConstraintValidator<MaxBytes, RawJson> {
        private int max;

        @Override
        public void initialize(MaxBytes limit) {
            max = limit.value();
        }

        @Override
        public boolean isValid(RawJson document, ConstraintValidatorContext context) {
            return document == null || Strings.utf8Length(document.text()) <= max;
        }
    }
}
