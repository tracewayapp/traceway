package com.tracewayapp.traceway.validation;

import com.tracewayapp.traceway.util.TextFormat;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** How long a text may be. An emoji counts as one character, where Jakarta's {@code Size} counts two. */
@Constraint(validatedBy = Characters.Validator.class)
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Characters {
    int min() default 0;

    int max() default Integer.MAX_VALUE;

    String message() default "{jakarta.validation.constraints.Size.message}";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<Characters, String> {
        private int min;
        private int max;

        @Override
        public void initialize(Characters length) {
            min = length.min();
            max = length.max();
        }

        @Override
        public boolean isValid(String text, ConstraintValidatorContext context) {
            int length = text == null ? 0 : TextFormat.runeCount(text);
            return length >= min && length <= max;
        }
    }
}
