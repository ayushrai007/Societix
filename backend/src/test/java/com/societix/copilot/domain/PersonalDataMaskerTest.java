package com.societix.copilot.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.societix.copilot.domain.PersonalDataMasker.Directory;
import com.societix.copilot.domain.PersonalDataMasker.Kind;
import com.societix.copilot.domain.PersonalDataMasker.Unit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** SOC-181, decided 2026-12-26: the question is masked for personal data before the model sees it. */
class PersonalDataMaskerTest {

    private static final Directory SOCIETY = new Directory(
            List.of("Rohit Sharma", "Priya Venkataraman", "Gurpreet Kaur Sandhu", "Mohd. Imran Qureshi",
                    "Lakshmi Iyer", "Bill Gates", "राजेश कुमार", "Name not given"),
            List.of(new Unit("1204", "Tower B", null), new Unit("302", null, "C"), new Unit("G-2", null, null),
                    new Unit("101", "1", null)),
            List.of("UP32ZZ01", "MH12AB1234"));

    private static String mask(String text) {
        return PersonalDataMasker.mask(text, SOCIETY).text();
    }

    private static String bare(String text) {
        return PersonalDataMasker.mask(text, Directory.EMPTY).text();
    }

    @Test
    void directoryNamesAreMaskedWholeOrByOneNameAndTheSamePersonKeepsOnePlaceholder() {
        assertThat(mask("Is Rohit Sharma allowed to park here? Sharma ji said yes."))
                .isEqualTo("Is [PERSON_1] allowed to park here? [PERSON_1] ji said yes.");
        assertThat(mask("Did priya venkataraman pay? Ask Lakshmi too."))
                .isEqualTo("Did [PERSON_1] pay? Ask [PERSON_2] too.");
        assertThat(mask("Mohd. Imran Qureshi and Qureshi")).isEqualTo("[PERSON_1] and [PERSON_1]");
    }

    @Test
    void hindiInLatinScriptAndCommonIndianSurnamesFromTheDirectory() {
        assertThat(mask("Sharmaji ne bola ki Gurpreet didi ka parcel gate pe aaya hai"))
                .isEqualTo("[PERSON_1] ne bola ki [PERSON_2] didi ka parcel gate pe aaya hai");
        assertThat(mask("Iyer aunty aur Sandhu uncle ka maintenance kitna hai?"))
                .isEqualTo("[PERSON_1] aunty aur [PERSON_2] uncle ka maintenance kitna hai?");
        assertThat(mask("राजेश कुमार का बिल")).isEqualTo("[PERSON_1] का बिल");
    }

    @Test
    void namesThatAreCommonWordsAreMaskedOnlyWholeAndThePlaceholderNameIsNotAName() {
        assertThat(mask("My bill is due; Bill Gates paid his.")).isEqualTo("My bill is due; [PERSON_1] paid his.");
        assertThat(mask("The name is not given on the form")).isEqualTo("The name is not given on the form");
    }

    @Test
    void namesOutsideTheDirectoryAreMaskedAfterATitleOrBeforeAnAddressForm() {
        assertThat(bare("Mrs Fernandes and Dr. Anil Kapoor complained")).isEqualTo(
                "Mrs [PERSON_1] and Dr. [PERSON_2] complained");
        assertThat(bare("smt pillai, Shri Ramesh Babu and Pinto uncle")).isEqualTo(
                "smt [PERSON_1], Shri [PERSON_2] and [PERSON_3] uncle");
        assertThat(bare("Mehtaji asked, verma ji agreed")).isEqualTo("[PERSON_1] asked, [PERSON_2] ji agreed");
        assertThat(bare("Secretary ji, please approve. Thanks ji")).isEqualTo("Secretary ji, please approve. Thanks ji");
    }

    @ParameterizedTest
    @ValueSource(strings = {"98765 43210", "9876543210", "+91 98765 43210", "+91-98765-43210", "+919876543210",
            "09876543210", "0091 9876543210", "(+91) 98765-43210", "98 76 54 32 10"})
    void indianMobileNumbersInAnyCommonFormat(String phone) {
        assertThat(bare("Call me on " + phone + " please")).isEqualTo("Call me on [PHONE_1] please");
    }

    @Test
    void theSameNumberWrittenTwoWaysIsOnePhoneAndLandlinesAreMaskedToo() {
        assertThat(bare("98765 43210 or +91-9876543210, else 87654 32109"))
                .isEqualTo("[PHONE_1] or [PHONE_1], else [PHONE_2]");
        assertThat(bare("Office: 022 2345 6789 or 080-23456789")).isEqualTo("Office: [PHONE_1] or [PHONE_2]");
    }

    @Test
    void datesAmountsYearsAndShortNumbersAreLeftForTheModel() {
        String text = "Totals from 2026-01-01 to 2026-02-28 for FY 2025-26? I paid Rs 12,500 on 15 March, "
                + "about 1,20,000 a year, 3 times.";
        assertThat(mask(text)).isEqualTo(text);
    }

    @Test
    void aadhaarIsMaskedOnlyWhenItsVerhoeffCheckDigitIsRightAndOtherwiseAsANumber() {
        assertThat(PersonalDataMasker.verhoeffValid("2363")).isTrue();
        assertThat(PersonalDataMasker.verhoeffValid("2364")).isFalse();
        String valid = withCheckDigit("23456789012");
        String wrong = valid.substring(0, 11) + (char) ('0' + (valid.charAt(11) - '0' + 1) % 10);
        assertThat(PersonalDataMasker.verhoeffValid(valid)).isTrue();
        assertThat(PersonalDataMasker.verhoeffValid(wrong)).isFalse();

        assertThat(bare("Aadhaar " + spaced(valid))).isEqualTo("Aadhaar [AADHAAR_1]");
        assertThat(bare("Aadhaar " + valid)).isEqualTo("Aadhaar [AADHAAR_1]");
        assertThat(bare("Aadhaar " + spaced(wrong).replace(' ', '-'))).isEqualTo("Aadhaar [NUMBER_1]");
        // An Aadhaar never starts with 0 or 1; such a twelve-digit number is still masked, as a number.
        assertThat(bare("Account 1234 5678 9012 and 001234567890")).isEqualTo("Account [NUMBER_1] and [NUMBER_2]");
    }

    @Test
    void panEmailAndUpiIds() {
        assertThat(bare("PAN ABCPK1234F, pan abcpk1234f")).isEqualTo("PAN [PAN_1], pan [PAN_1]");
        assertThat(bare("Mail rohit.sharma+society@example.co.in or pay rohit@okaxis or 9876543210@ybl."))
                .isEqualTo("Mail [EMAIL_1] or pay [UPI_1] or [UPI_2].");
    }

    @Test
    void vehicleNumbersByPatternAndFromTheDirectory() {
        assertThat(mask("Whose car is MH 12 AB 1234? Same as mh12ab1234")).isEqualTo(
                "Whose car is [VEHICLE_1]? Same as [VEHICLE_1]");
        assertThat(bare("KA-01-HH-1234, DL3CAB1234, 22 BH 1234 AA and MH 12 1234")).isEqualTo(
                "[VEHICLE_1], [VEHICLE_2], [VEHICLE_3] and [VEHICLE_4]");
        // A registration the society holds, in a form no pattern reads.
        assertThat(mask("Scooter UP 32 ZZ 01 is parked in my slot")).isEqualTo("Scooter [VEHICLE_1] is parked in my slot");
        assertThat(bare("Go up 12 2026 steps")).isEqualTo("Go up 12 2026 steps");
    }

    @Test
    void flatsWrittenTheWaysMembersWriteThem() {
        assertThat(bare("B-1204 and b/302 and B1204")).isEqualTo("[UNIT_1] and [UNIT_2] and [UNIT_1]");
        assertThat(bare("flat 302, Flat No. 12, house #7, unit: A-101")).isEqualTo(
                "flat [UNIT_1], Flat No. [UNIT_2], house #[UNIT_3], unit: [UNIT_4]");
        assertThat(bare("wing A 12, A wing 1204, tower 3 flat 1204, B-wing 1204 = B-1204")).isEqualTo(
                "wing [UNIT_1], [UNIT_2], tower [UNIT_3], [UNIT_4] = [UNIT_4]");
        assertThat(bare("Which wing pays for the lift? Tower B is done.")).isEqualTo(
                "Which wing pays for the lift? Tower B is done.");
    }

    @Test
    void theSocietysOwnUnitLabelsWithTheirBlocks() {
        assertThat(mask("Tower B 1204 and B-1204 are one flat")).isEqualTo("[UNIT_1] and [UNIT_1] are one flat");
        assertThat(mask("Leak in G-2 and in C 302")).isEqualTo("Leak in [UNIT_1] and in [UNIT_2]");
        // Block 1, unit 101: only as two parts, so the amount 1101 is not a unit.
        assertThat(mask("1-101 owes 1101")).isEqualTo("[UNIT_1] owes 1101");
    }

    @Test
    void aQuestionWithEverythingInItAndItsValuesNeverInTheTextOrToString() {
        PersonalDataMasker.Masked masked = PersonalDataMasker.mask(
                "Rohit Sharma (B-1204, 98765 43210, rohit@example.com) owes how much? Sharma said FY 2025-26.",
                SOCIETY);
        assertThat(masked.text()).isEqualTo(
                "[PERSON_1] ([UNIT_1], [PHONE_1], [EMAIL_1]) owes how much? [PERSON_1] said FY 2025-26.");
        assertThat(masked.counts()).isEqualTo(Map.of(Kind.PERSON, 1, Kind.UNIT, 1, Kind.PHONE, 1, Kind.EMAIL, 1));
        assertThat(masked.changed()).isTrue();
        assertThat(masked.toString()).contains("[PERSON_1]").doesNotContain("Rohit").doesNotContain("Sharma")
                .doesNotContain("1204").doesNotContain("98765").doesNotContain("example.com");
        assertThat(PersonalDataMasker.mask("How do I approve a new member?", SOCIETY).changed()).isFalse();
    }

    @Test
    void theReplyGetsTheMembersOwnWordsBackOnlyForPlaceholdersFromTheirQuestion() {
        PersonalDataMasker.Masked masked = PersonalDataMasker.mask(
                "Can Sharmaji of B wing 1204 park here, and does B-1204 pay for it? Call 98765-43210", SOCIETY);
        assertThat(masked.text()).isEqualTo(
                "Can [PERSON_1] of [UNIT_1] park here, and does [UNIT_1] pay for it? Call [PHONE_1]");
        // The first spelling the member typed, as they typed it; [PERSON_2], [UNIT_9] and [3] were not
        // placeholders of this question, and other bracketed text is left alone.
        assertThat(masked.restore("[PERSON_1] may park at [UNIT_1]; ask [PERSON_2] at [UNIT_9] or [PHONE_1] [3]. "
                + "[person_1] [NOTE]")).isEqualTo(
                "Sharmaji may park at B wing 1204; ask [PERSON_2] at [UNIT_9] or 98765-43210 [3]. [person_1] [NOTE]");
        // A placeholder the member typed was never ours, so a model echoing it gets nothing back.
        PersonalDataMasker.Masked typed = PersonalDataMasker.mask("What is [PERSON_1]?", SOCIETY);
        assertThat(typed.restore("[PERSON_1] is a placeholder")).isEqualTo("[PERSON_1] is a placeholder");
    }

    @Test
    void workersAndVisitorsNamesFromTheDirectoryButNotWhatGuardsTypeForADelivery() {
        Directory gate = new Directory(List.of("Ramesh Yadav", "Swiggy", "Amazon delivery", "Kavita Menon"),
                List.of(), List.of());
        assertThat(PersonalDataMasker.mask("Did Yadav come today, with Kavita? My Swiggy order and the Amazon "
                + "parcel came", gate).text())
                .isEqualTo("Did [PERSON_1] come today, with [PERSON_2]? My Swiggy order and the Amazon parcel came");
    }

    @Test
    void aPlaceholderTheMemberTypedIsNotTakenForOneOfOurs() {
        assertThat(mask("What is [PERSON_1]? Rohit Sharma asked")).isEqualTo("What is (PERSON_1)? [PERSON_1] asked");
        assertThat(PersonalDataMasker.withoutPlaceholders("Call [PHONE_1] about [UNIT_12] [3]"))
                .isEqualTo("Call   about   [3]");
    }

    /**
     * Each script's zero, for every decimal digit set a question may be typed in: Devanagari, Bengali,
     * Gurmukhi, Gujarati, Odia, Tamil, Telugu, Kannada, Malayalam, fullwidth, and one outside the Basic
     * Multilingual Plane (two characters per digit), with ASCII for comparison.
     */
    @ParameterizedTest
    @ValueSource(ints = {0x0966, 0x09E6, 0x0A66, 0x0AE6, 0x0B66, 0x0BE6, 0x0C66, 0x0CE6, 0x0D66, 0xFF10, 0x1D7D8,
            '0'})
    void everyNumberPatternReadsDecimalDigitsInAnyScriptAndTheReplyGetsTheMembersScriptBack(int zero) {
        String phone = in(zero, "98765 43210");
        String aadhaar = in(zero, spaced(withCheckDigit("23456789012")));
        String account = in(zero, "001234567890");
        String pan = "ABCPK" + in(zero, "1234") + "F";
        String plate = "MH " + in(zero, "12") + " AB " + in(zero, "1234");
        String bharat = in(zero, "22") + " BH " + in(zero, "1234") + " AA";
        String flat = in(zero, "302");
        String code = "B-" + in(zero, "1204");
        String landline = in(zero, "022 2345 6789");
        String question = "माझा नंबर " + phone + ", आधार " + aadhaar + ", खाते " + account + ", PAN " + pan
                + ", गाडी " + plate + " / " + bharat + ", flat " + flat + ", " + code + ", office " + landline
                + ", Tower B " + in(zero, "1204"); // the society's own flat, the same as B-1204
        PersonalDataMasker.Masked masked = PersonalDataMasker.mask(question, SOCIETY);

        assertThat(masked.text()).isEqualTo("माझा नंबर [PHONE_1], आधार [AADHAAR_1], खाते [NUMBER_1], PAN [PAN_1], "
                + "गाडी [VEHICLE_1] / [VEHICLE_2], flat [UNIT_1], [UNIT_2], office [PHONE_2], [UNIT_2]");
        // Not one digit of the member's, in their script or in ASCII, is left for the model.
        assertThat(PersonalDataMasker.withoutPlaceholders(masked.text()).codePoints().noneMatch(Character::isDigit))
                .isTrue();
        assertThat(masked.restore("Call [PHONE_1] about [UNIT_2]; [AADHAAR_1] and [PAN_1] are on file."))
                .isEqualTo("Call " + phone + " about " + code + "; " + aadhaar + " and " + pan + " are on file.");
    }

    @Test
    void oneNumberMixingScriptsIsMaskedWholeAndIsTheSameValueAsInAnotherScript() {
        // Devanagari, ASCII and Gujarati digits in one mobile number, then the same number all in Bengali.
        String mixed = "९८७६५" + "43" + in(0x0AE6, "210");
        String bengali = in(0x09E6, "9876543210");
        PersonalDataMasker.Masked masked = PersonalDataMasker.mask(
                "कॉल करा " + mixed + " किंवा " + bengali + " किंवा 98765 43210; flat B-१२" + "04", SOCIETY);
        assertThat(masked.text()).isEqualTo("कॉल करा [PHONE_1] किंवा [PHONE_1] किंवा [PHONE_1]; flat [UNIT_1]");
        // The first spelling the member typed comes back, as they typed it.
        assertThat(masked.restore("[PHONE_1] / [UNIT_1]")).isEqualTo(mixed + " / B-१२04");
        // A plain amount is not personal data, and stays in the member's script.
        assertThat(mask("मेंटेनन्स ५००० रुपये आहे का?")).isEqualTo("मेंटेनन्स ५००० रुपये आहे का?");
    }

    @Test
    void aPlaceholderTheMemberTypedWithDigitsInAnotherScriptIsNotTakenForOneOfOurs() {
        assertThat(mask("[PERSON_१] काय आहे? Rohit Sharma")).isEqualTo("(PERSON_१) काय आहे? [PERSON_1]");
    }

    /** {@code ascii} with each ASCII digit written in the script whose zero is {@code zero}. */
    private static String in(int zero, String ascii) {
        StringBuilder out = new StringBuilder();
        ascii.codePoints().forEach(c -> out.appendCodePoint(c >= '0' && c <= '9' ? zero + (c - '0') : c));
        return out.toString();
    }

    private static String withCheckDigit(String eleven) {
        for (char digit = '0'; digit <= '9'; digit++) {
            if (PersonalDataMasker.verhoeffValid(eleven + digit)) {
                return eleven + digit;
            }
        }
        throw new AssertionError("no Verhoeff check digit");
    }

    private static String spaced(String twelve) {
        return twelve.substring(0, 4) + " " + twelve.substring(4, 8) + " " + twelve.substring(8);
    }
}
