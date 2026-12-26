package com.societix.migration.source;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TallyXmlReaderTest {

    private final TallyXmlReader reader = new TallyXmlReader();

    @Test
    void readsGroupsLedgersAndBalancedVouchersWithTallysSignConverted() {
        SourceReadResult result = read("tally-balanced.xml");

        assertThat(result.errors()).isEmpty();
        assertThat(result.complete()).isTrue();
        assertThat(result.groups()).containsExactly(new SourceGroup("Members Dues", "Sundry Debtors", "g-members"));
        assertThat(result.vouchers()).hasSize(2);

        SourceVoucher receipt = result.vouchers().getFirst();
        assertThat(receipt.sourceKey()).isEqualTo("v-1");
        assertThat(receipt.type()).isEqualTo("Receipt");
        assertThat(receipt.number()).isEqualTo("1");
        assertThat(receipt.date()).isEqualTo(LocalDate.of(2024, 4, 5));
        assertThat(receipt.cancelled()).isFalse();
        assertThat(receipt.lines()).containsExactly(
                new SourceVoucherLine("A-101", 0, 350_000),
                new SourceVoucherLine("Bank of India", 350_000, 0));

        SourceVoucher journal = result.vouchers().get(1);
        assertThat(journal.sourceKey()).as("REMOTEID is the key when there is no GUID").isEqualTo("v-2");
        assertThat(journal.lines()).containsExactly(
                new SourceVoucherLine("A-101", 350_025, 0),
                new SourceVoucherLine("Maintenance Charges", 0, 350_025));
    }

    @Test
    void aVoucherOfAYearEndClosingTypeIsMarkedSoItIsListedAndNotPosted() {
        SourceReadResult result = read("tally-year-end-closing.xml");

        assertThat(result.errors()).isEmpty();
        assertThat(result.vouchers()).extracting(SourceVoucher::sourceKey, SourceVoucher::yearEndClosing,
                        SourceVoucher::postable)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("v-1", false, true),
                        // "Year-End  Closing": case, hyphens and spaces are ignored.
                        org.assertj.core.groups.Tuple.tuple("v-close", true, false),
                        // Cancelled wins: it is listed as cancelled, not as a closing entry.
                        org.assertj.core.groups.Tuple.tuple("v-close-cancelled", false, false));
        assertThat(YearEndClosing.isClosingType("Journal")).isFalse();
        assertThat(YearEndClosing.isClosingType("closing_entries")).isTrue();
    }

    @Test
    void readsOpeningBalancesAsDebitPositivePaise() {
        SourceReadResult result = read("tally-balanced.xml");

        assertThat(result.ledgers()).containsExactly(
                new SourceLedger("Bank of India", "Bank Accounts", 12_500_050, "l-bank"),
                new SourceLedger("Maintenance Charges", "Primary", -12_500_050, "l-maint"),
                new SourceLedger("A-101", "Members Dues", 0, "l-a101"));
        assertThat(result.openingBalanceDifferenceMinor()).isZero();
    }

    @Test
    void anUnbalancedVoucherIsAnErrorRowAndTheRestIsStillRead() {
        SourceReadResult result = read("tally-unbalanced.xml");

        assertThat(result.complete()).isTrue();
        assertThat(result.vouchers()).extracting(SourceVoucher::sourceKey).containsExactly("v-ok");
        assertThat(result.errors()).singleElement().satisfies(error -> {
            assertThat(error.location()).contains("VOUCHER 1").contains("number 9");
            assertThat(error.message()).contains("do not balance").contains("1200.00").contains("1100.00");
        });
        assertNoNarrationInErrors(result);
    }

    @Test
    void malformedAmountsDatesAndSignsAreErrorRowsWithoutNarration() {
        SourceReadResult result = read("tally-malformed-amount.xml");

        assertThat(result.complete()).isTrue();
        assertThat(result.ledgers()).isEmpty();
        assertThat(result.vouchers()).isEmpty();
        assertThat(result.errors()).extracting(ReadError::message).containsExactly(
                "OPENINGBALANCE is not a number with at most 2 decimals",
                "AMOUNT is missing or is not a number with at most 2 decimals",
                "AMOUNT is missing or is not a number with at most 2 decimals",
                "DATE is not a valid date in the form YYYYMMDD",
                "ISDEEMEDPOSITIVE disagrees with the sign of AMOUNT");
        assertThat(result.errors().get(1).location()).contains("VOUCHER 1, entry 1");
        assertNoNarrationInErrors(result);
    }

    @Test
    void readsAUtf16ExportWithAByteOrderMark() {
        SourceReadResult result = read("tally-utf16-bom.xml");

        assertThat(result.errors()).isEmpty();
        assertThat(result.ledgers()).containsExactly(new SourceLedger("Société Fund ₹", "Reserves", 75, "l-utf16"));
    }

    @Test
    void readsUtf16WithoutAByteOrderMark() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA><TALLYMESSAGE>"
                + "<LEDGER NAME=\"Corpus\"><GUID>k</GUID></LEDGER>"
                + "</TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";
        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_16LE)));

        assertThat(result.errors()).isEmpty();
        assertThat(result.ledgers()).extracting(SourceLedger::name).containsExactly("Corpus");
    }

    @Test
    void anExternalEntityIsNeverResolved() {
        SourceReadResult result = read("tally-xxe.xml");

        assertThat(result.complete()).isFalse();
        assertThat(result.ledgers()).isEmpty();
        assertThat(result.errors()).isNotEmpty();
        assertThat(result.errors().toString()).doesNotContain("root:");
    }

    @Test
    void anExternalEntityPointingAtALocalFileDoesNotLeakIt(@TempDir Path dir) throws IOException {
        Path secret = Files.writeString(dir.resolve("secret.txt"), "TOP-SECRET-MARKER");
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE ENVELOPE [<!ENTITY s SYSTEM \"" + secret.toUri() + "\">]>"
                + "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA><TALLYMESSAGE>"
                + "<LEDGER NAME=\"x\"><GUID>k</GUID><PARENT>&s;</PARENT></LEDGER>"
                + "</TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.complete()).isFalse();
        assertThat(result.ledgers()).isEmpty();
        assertThat(result.toString()).doesNotContain("TOP-SECRET-MARKER");
    }

    @Test
    void stopsAtTheElementAndSizeCaps() {
        byte[] file = bytes("tally-balanced.xml");

        SourceReadResult elements = new TallyXmlReader(new ReadLimits(1_000_000, 10, 100))
                .read(new ByteArrayInputStream(file));
        assertThat(elements.complete()).isFalse();
        assertThat(elements.errors()).extracting(ReadError::message).contains("the file has more than 10 elements");

        SourceReadResult size = new TallyXmlReader(new ReadLimits(100, 1_000_000, 100))
                .read(new ByteArrayInputStream(file));
        assertThat(size.complete()).isFalse();
        assertThat(size.errors()).extracting(ReadError::message).contains("the file is larger than the 100-byte limit");
    }

    @Test
    void aRepeatedSourceKeyIsAnError() {
        String voucher = "<TALLYMESSAGE><VOUCHER><DATE>20240401</DATE><GUID>same</GUID>"
                + "<VOUCHERTYPENAME>Journal</VOUCHERTYPENAME>"
                + "<ALLLEDGERENTRIES.LIST><LEDGERNAME>A</LEDGERNAME><AMOUNT>-1</AMOUNT></ALLLEDGERENTRIES.LIST>"
                + "<ALLLEDGERENTRIES.LIST><LEDGERNAME>B</LEDGERNAME><AMOUNT>1</AMOUNT></ALLLEDGERENTRIES.LIST>"
                + "</VOUCHER></TALLYMESSAGE>";
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>" + voucher + voucher
                + "</REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.vouchers()).hasSize(1);
        assertThat(result.errors()).singleElement()
                .satisfies(error -> assertThat(error.message()).contains("appears more than once"));
    }

    @Test
    void anOpeningBalanceWhoseSignCannotBeReversedIsAnErrorRow() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA><TALLYMESSAGE>"
                + "<LEDGER NAME=\"Edge\"><GUID>l-edge</GUID><PARENT>Primary</PARENT>"
                + "<OPENINGBALANCE>-92233720368547758.08</OPENINGBALANCE></LEDGER>"
                + "<LEDGER NAME=\"Max\"><GUID>l-max</GUID><PARENT>Primary</PARENT>"
                + "<OPENINGBALANCE>92233720368547758.07</OPENINGBALANCE></LEDGER>"
                + "</TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.ledgers()).containsExactly(new SourceLedger("Max", "Primary", -Long.MAX_VALUE, "l-max"));
        assertThat(result.errors()).singleElement().satisfies(error -> {
            assertThat(error.location()).contains("LEDGER");
            assertThat(error.message()).isEqualTo(
                    "OPENINGBALANCE is too large to convert to a debit-positive amount");
        });
    }

    @Test
    void aVoucherAmountWhoseSignCannotBeReversedIsAnErrorRow() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA><TALLYMESSAGE>"
                + "<VOUCHER><DATE>20240401</DATE><GUID>v-edge</GUID><VOUCHERTYPENAME>Journal</VOUCHERTYPENAME>"
                + "<ALLLEDGERENTRIES.LIST><LEDGERNAME>A</LEDGERNAME>"
                + "<AMOUNT>-92233720368547758.08</AMOUNT></ALLLEDGERENTRIES.LIST>"
                + "<ALLLEDGERENTRIES.LIST><LEDGERNAME>B</LEDGERNAME>"
                + "<AMOUNT>-92233720368547758.08</AMOUNT></ALLLEDGERENTRIES.LIST>"
                + "</VOUCHER></TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.vouchers()).isEmpty();
        assertThat(result.errors()).hasSize(2).allSatisfy(error ->
                assertThat(error.message()).isEqualTo("AMOUNT is too large to convert to a debit amount"));
        assertThat(result.errors().getFirst().location()).contains("VOUCHER 1, entry 1");
    }

    @Test
    void aCancelledVoucherIsKeptAndMarked() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA><TALLYMESSAGE>"
                + "<VOUCHER><DATE>20240401</DATE><GUID>c</GUID><VOUCHERTYPENAME>Receipt</VOUCHERTYPENAME>"
                + "<ISCANCELLED>Yes</ISCANCELLED></VOUCHER>"
                + "</TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.errors()).isEmpty();
        assertThat(result.vouchers()).singleElement().satisfies(v -> assertThat(v.cancelled()).isTrue());
    }

    @Test
    void readsAStatedClosingBalanceAsDebitPositivePaiseAndRejectsAMalformedOne() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Bank\"><GUID>l-b</GUID><OPENINGBALANCE>-10.00</OPENINGBALANCE>"
                + "<CLOSINGBALANCE>-25.50</CLOSINGBALANCE></LEDGER></TALLYMESSAGE>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Fund\"><GUID>l-f</GUID><OPENINGBALANCE>10.00</OPENINGBALANCE>"
                + "</LEDGER></TALLYMESSAGE>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Bad\"><GUID>l-x</GUID><CLOSINGBALANCE>1.234</CLOSINGBALANCE>"
                + "</LEDGER></TALLYMESSAGE>"
                + "</REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.ledgers()).containsExactly(
                new SourceLedger("Bank", null, 1_000, "l-b", 2_550L),
                new SourceLedger("Fund", null, -1_000, "l-f"));
        assertThat(result.ledgers().get(1).closingBalanceMinor()).isNull();
        assertThat(result.errors()).singleElement()
                .satisfies(error -> assertThat(error.message()).contains("CLOSINGBALANCE"));
    }

    @Test
    void marksTheProfitAndLossLedgerByItsReservedNameOrItsName() {
        String xml = "<ENVELOPE><BODY><IMPORTDATA><REQUESTDATA>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Surplus Account\" RESERVEDNAME=\"Profit &amp; Loss A/c\">"
                + "<GUID>l-pl</GUID><OPENINGBALANCE>300.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Income &amp; Expenditure A/c\"><GUID>l-ie</GUID></LEDGER></TALLYMESSAGE>"
                + "<TALLYMESSAGE><LEDGER NAME=\"Cash\" RESERVEDNAME=\"Cash\"><GUID>l-c</GUID>"
                + "<OPENINGBALANCE>-300.00</OPENINGBALANCE></LEDGER></TALLYMESSAGE>"
                + "</REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>";

        SourceReadResult result = reader.read(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));

        assertThat(result.errors()).isEmpty();
        assertThat(result.ledgers()).extracting(SourceLedger::name, SourceLedger::profitAndLoss).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Surplus Account", true),
                org.assertj.core.groups.Tuple.tuple("Income & Expenditure A/c", true),
                org.assertj.core.groups.Tuple.tuple("Cash", false));
    }

    private static void assertNoNarrationInErrors(SourceReadResult result) {
        assertThat(result.errors().toString()).doesNotContain("PRIVATE-NARRATION-TEXT");
    }

    private SourceReadResult read(String name) {
        return reader.read(new ByteArrayInputStream(bytes(name)));
    }

    static byte[] bytes(String name) {
        try (InputStream in = TallyXmlReaderTest.class.getResourceAsStream("/migration/" + name)) {
            assertThat(in).as(name).isNotNull();
            return in.readAllBytes();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
