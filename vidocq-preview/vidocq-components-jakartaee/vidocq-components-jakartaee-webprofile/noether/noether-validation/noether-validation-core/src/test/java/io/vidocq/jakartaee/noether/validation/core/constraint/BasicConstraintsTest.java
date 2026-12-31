/*
 * Copyright (c) 2026 Yann Blazart, Antoine Sabot-Durand and the Vidocq contributors
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the Eclipse
 * Public License, v. 2.0 are satisfied: GNU General Public License, version 2
 * or any later version, which is available at
 * https://www.gnu.org/licenses/old-licenses/gpl-2.0.html
 *
 * It is also made available under the European Union Public Licence v. 1.2,
 * which is available at
 * https://joinup.ec.europa.eu/collection/eupl/eupl-text-eupl-12
 *
 * SPDX-License-Identifier: EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later
 */
package io.vidocq.jakartaee.noether.validation.core.constraint;

import static io.vidocq.jakartaee.noether.validation.core.constraint.TestSupport.annotation;
import static io.vidocq.jakartaee.noether.validation.core.constraint.TestSupport.pattern;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import jakarta.validation.constraints.AssertFalse;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Pattern;

import java.time.Duration;

import org.junit.jupiter.api.Test;

/** Tests for the boolean, null, text and pattern constraints (Jakarta Validation 3.1, section 6.1). */
class BasicConstraintsTest {

    static class F {
        @AssertTrue Object assertTrue;
        @AssertFalse Object assertFalse;
        @NotNull Object notNull;
        @Null Object isNull;
        @NotBlank Object notBlank;
        @Pattern(regexp = "[a-z]+") Object lower;
        @Pattern(regexp = "[a-z]+", flags = Pattern.Flag.CASE_INSENSITIVE) Object anyCase;
        @Pattern(regexp = "[a-z") Object broken;
        @Email Object email;
        @Email(regexp = ".*@example\\.com") Object emailRegexp;
        @Email(regexp = "[A-Z].*", flags = Pattern.Flag.CASE_INSENSITIVE) Object emailFlags;
    }

    @Test
    void assertTrueAndFalse() {
        assertThat(pattern(new AssertTrueValidatorForBoolean(), annotation(F.class, "assertTrue", AssertTrue.class), true, false, null)).isEqualTo("TFT");
        assertThat(pattern(new AssertFalseValidatorForBoolean(), annotation(F.class, "assertFalse", AssertFalse.class), true, false, null)).isEqualTo("FTT");
    }

    @Test
    void notNullAndNull() {
        assertThat(pattern(new NotNullValidatorForObject(), annotation(F.class, "notNull", NotNull.class), "x", "", null)).isEqualTo("TTF");
        assertThat(pattern(new NullValidatorForObject(), annotation(F.class, "isNull", Null.class), "x", "", null)).isEqualTo("FFT");
    }

    @Test
    void notBlank() {
        var a = annotation(F.class, "notBlank", NotBlank.class);
        assertThat(pattern(new NotBlankValidatorForCharSequence(), a, "x", " x ", "", " ", "\t\n\r ", new StringBuilder("  "), new StringBuilder("a"), null)).isEqualTo("TTFFFFTF");
    }

    @Test
    void patternConstraint() {
        var a = annotation(F.class, "lower", Pattern.class);
        // the whole value must match, not a substring
        assertThat(pattern(new PatternValidatorForCharSequence(), a, "abc", "abc1", "ABC", "", new StringBuilder("abc"), null)).isEqualTo("TFFFTT");
        var ci = annotation(F.class, "anyCase", Pattern.class);
        assertThat(pattern(new PatternValidatorForCharSequence(), ci, "abc", "ABC", "AB1", null)).isEqualTo("TTFT");
        var broken = annotation(F.class, "broken", Pattern.class);
        var brokenValidator = new PatternValidatorForCharSequence();
        assertThatThrownBy(() -> brokenValidator.initialize(broken)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emailDefaultRule() {
        var a = annotation(F.class, "email", Email.class);
        var v = new EmailValidatorForCharSequence();
        assertThat(pattern(v, a,
                "john@example.com", "a.b+c@sub.example.org", "john@localhost", "x@y.z", "o'neil@example.com", new StringBuilder("a@b.co"), "", null))
                .isEqualTo("TTTTTTTT");
        assertThat(pattern(v, a,
                "john", "@example.com", "john@", "john@@example.com", "jo hn@example.com", "john@exa mple.com", ".john@example.com",
                "john.@example.com", "jo..hn@example.com", "john@-example.com", "john@example-.com", "john@example..com", "john@example.com."))
                .isEqualTo("FFFFFFFFFFFFF");
    }

    @Test
    void emailLengthLimits() {
        var a = annotation(F.class, "email", Email.class);
        var v = new EmailValidatorForCharSequence();
        assertThat(pattern(v, a, "a".repeat(64) + "@example.com", "a".repeat(65) + "@example.com",
                "a@" + "b".repeat(63) + ".com", "a@" + "b".repeat(64) + ".com")).isEqualTo("TFTF");
    }

    @Test
    void emailDomainAndAddressLengthBoundaries() {
        var a = annotation(F.class, "email", Email.class);
        String label = "b".repeat(63);
        String domain255 = label + '.' + label + '.' + label + '.' + label;
        String domain256 = label + '.' + label + '.' + label + '.' + "b".repeat(61) + ".cc";
        assertThat(domain255).hasSize(255);
        assertThat(domain256).hasSize(256);
        String local64 = "a".repeat(64);
        assertThat(local64 + '@' + domain255).hasSize(320);
        assertThat(pattern(new EmailValidatorForCharSequence(), a,
                "a@" + domain255, "a@" + domain256, local64 + '@' + domain255, local64 + '@' + domain256))
                .isEqualTo("TFTF");
    }

    @Test
    void emailRefusesAHugeInternationalizedDomainQuickly() {
        var a = annotation(F.class, "email", Email.class);
        var v = new EmailValidatorForCharSequence();
        v.initialize(a);
        StringBuilder value = new StringBuilder("a@");
        for (int i = 0; i < 2_000_000; i++) {
            value.appendCodePoint(0x4E00 + i % 4_000);
        }
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThat(v.isValid(value, TestSupport.CONTEXT)).isFalse());
        // under the raw bound, but past 1000 UTF-16 code units in one label: IDN.toASCII throws a bare RuntimeException
        assertThat(v.isValid("a@" + "例".repeat(1001), TestSupport.CONTEXT)).isFalse();
        assertThat(v.isValid("a@" + "例".repeat(256), TestSupport.CONTEXT)).isFalse();
    }

    @Test
    void emailRefusesAShortDomainThatNormalizationMakesTooLong() {
        var a = annotation(F.class, "email", Email.class);
        // U+FDFA expands to 18 code units and U+3300 to 4 under NFKC: past 1000 in one label once normalized
        assertThat(pattern(new EmailValidatorForCharSequence(), a,
                "a@" + "ﷺ".repeat(56), "a@" + "㌀".repeat(255))).isEqualTo("FF");
    }

    @Test
    void emailAcceptsADomainOfSupplementaryCharactersLongerThan255CodeUnits() {
        var a = annotation(F.class, "email", Email.class);
        String label = new String(Character.toChars(0x20000)).repeat(40);
        String domain = label + '.' + label + '.' + label + '.' + label;
        assertThat(domain).hasSize(323);
        assertThat(pattern(new EmailValidatorForCharSequence(), a, "a@" + domain, "a".repeat(64) + '@' + domain))
                .isEqualTo("TT");
    }

    @Test
    void emailInternationalizedDomain() {
        var a = annotation(F.class, "email", Email.class);
        assertThat(pattern(new EmailValidatorForCharSequence(), a, "john@bücher.example", "john@例え.jp")).isEqualTo("TT");
    }

    @Test
    void emailHonoursRegexpAndFlags() {
        var v = new EmailValidatorForCharSequence();
        var a = annotation(F.class, "emailRegexp", Email.class);
        assertThat(pattern(v, a, "a@example.com", "a@other.com", "not-an-email@", null)).isEqualTo("TFFT");
        var f = annotation(F.class, "emailFlags", Email.class);
        assertThat(pattern(new EmailValidatorForCharSequence(), f, "john@example.com", "John@example.com", "1john@example.com")).isEqualTo("TTF");
    }
}
