package com.societix.migration.source;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.xml.stream.Location;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Streams a Tally XML export ({@code ENVELOPE/BODY/IMPORTDATA/REQUESTDATA/TALLYMESSAGE}) and reads its
 * {@code GROUP}, {@code LEDGER} and {@code VOUCHER} records. Nothing is saved.
 *
 * <p>Only one record is held in memory at a time. DTDs and external entities are disabled, so an
 * export cannot make the reader open a file or URL. Problems become {@link ReadError} rows.
 *
 * <p>Tally's sign convention: a negative {@code AMOUNT}, {@code OPENINGBALANCE} or {@code CLOSINGBALANCE}
 * is a debit. A ledger's optional {@code CLOSINGBALANCE} is read for verification (SOC-202). The ledger that
 * carries the accumulated surplus is marked ({@link ProfitAndLossLedger}).
 */
public final class TallyXmlReader {

    private static final int MAX_DEPTH = 64;
    private static final DateTimeFormatter TALLY_DATE =
            DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT);

    private final ReadLimits limits;

    public TallyXmlReader() {
        this(ReadLimits.DEFAULT);
    }

    public TallyXmlReader(ReadLimits limits) {
        this.limits = limits;
    }

    public SourceReadResult read(InputStream input) {
        return new Run(limits).read(input);
    }

    static XMLInputFactory secureFactory() {
        XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        return factory;
    }

    /** A record's elements, held only while that record is interpreted. */
    private record Node(String name, Map<String, String> attributes, StringBuilder content, List<Node> children) {

        String text() {
            return content.toString().strip();
        }

        Optional<Node> child(String childName) {
            return children.stream().filter(c -> c.name.equals(childName)).findFirst();
        }

        String childText(String childName) {
            return child(childName).map(Node::text).filter(t -> !t.isEmpty()).orElse(null);
        }

        String attribute(String attributeName) {
            String value = attributes.get(attributeName);
            return value == null || value.isBlank() ? null : value.strip();
        }
    }

    private static final class LimitReachedException extends RuntimeException {
        LimitReachedException(String message) {
            super(message, null, false, false);
        }
    }

    private static final class Run {
        private final ReadLimits limits;
        private final ErrorList errors;
        private final List<SourceGroup> groups = new ArrayList<>();
        private final List<SourceLedger> ledgers = new ArrayList<>();
        private final List<SourceVoucher> vouchers = new ArrayList<>();
        private final Set<String> keys = new HashSet<>();
        private long elements;
        private int voucherCount;
        private int ledgerCount;
        private int groupCount;

        Run(ReadLimits limits) {
            this.limits = limits;
            this.errors = new ErrorList(limits.maxErrors());
        }

        SourceReadResult read(InputStream input) {
            boolean complete = true;
            XMLStreamReader xml = null;
            try (Reader text = new ControlReferenceFilter(TextInput.open(input, limits.maxBytes()))) {
                xml = secureFactory().createXMLStreamReader(text);
                walk(xml);
            } catch (TextInput.TooLargeException tooLarge) {
                complete = false;
                errors.add("file", "the file is larger than the " + limits.maxBytes() + "-byte limit");
            } catch (LimitReachedException limit) {
                complete = false;
                errors.add("file", limit.getMessage());
            } catch (XMLStreamException malformed) {
                complete = false;
                if (malformed.getNestedException() instanceof TextInput.TooLargeException) {
                    errors.add("file", "the file is larger than the " + limits.maxBytes() + "-byte limit");
                } else if (malformed.getNestedException() instanceof java.nio.charset.CharacterCodingException) {
                    errors.add(at(malformed.getLocation()), "the file is not valid UTF-8 or UTF-16 text");
                } else {
                    errors.add(at(malformed.getLocation()), "the file is not well-formed XML, or it uses a DTD or"
                            + " an entity, which is not allowed; reading stopped here");
                }
            } catch (IOException unreadable) {
                complete = false;
                errors.add("file", "the file could not be read as UTF-8 or UTF-16 text");
            } finally {
                close(xml);
            }
            return new SourceReadResult(groups, ledgers, vouchers, errors.toList(), complete);
        }

        private void walk(XMLStreamReader xml) throws XMLStreamException {
            Deque<String> path = new ArrayDeque<>();
            boolean sawEnvelope = false;
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    count();
                    String name = xml.getLocalName();
                    if (path.isEmpty()) {
                        sawEnvelope = "ENVELOPE".equals(name);
                    }
                    if ("TALLYMESSAGE".equals(path.peek()) && isRecord(name)) {
                        int line = xml.getLocation().getLineNumber();
                        handle(readNode(xml, path.size() + 1), line);
                    } else {
                        path.push(name);
                        if (path.size() > MAX_DEPTH) {
                            throw new LimitReachedException("the XML is nested deeper than " + MAX_DEPTH + " levels");
                        }
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    path.pop();
                }
            }
            if (!sawEnvelope) {
                errors.add("file", "the file is not a Tally export: its root element is not ENVELOPE");
            }
        }

        private static boolean isRecord(String name) {
            return "LEDGER".equals(name) || "GROUP".equals(name) || "VOUCHER".equals(name);
        }

        private Node readNode(XMLStreamReader xml, int depth) throws XMLStreamException {
            if (depth > MAX_DEPTH) {
                throw new LimitReachedException("the XML is nested deeper than " + MAX_DEPTH + " levels");
            }
            Map<String, String> attributes = new LinkedHashMap<>();
            for (int i = 0; i < xml.getAttributeCount(); i++) {
                attributes.put(xml.getAttributeLocalName(i), xml.getAttributeValue(i));
            }
            Node node = new Node(xml.getLocalName(), attributes, new StringBuilder(), new ArrayList<>());
            while (xml.hasNext()) {
                int event = xml.next();
                switch (event) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        count();
                        node.children().add(readNode(xml, depth + 1));
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> node.content().append(xml.getText());
                    case XMLStreamConstants.END_ELEMENT -> {
                        return node;
                    }
                    default -> {
                        // comments and processing instructions carry no data
                    }
                }
            }
            return node;
        }

        private void count() {
            if (++elements > limits.maxElements()) {
                throw new LimitReachedException("the file has more than " + limits.maxElements() + " elements");
            }
        }

        private void handle(Node record, int line) {
            switch (record.name()) {
                case "GROUP" -> group(record, line);
                case "LEDGER" -> ledger(record, line);
                default -> voucher(record, line);
            }
        }

        private void group(Node node, int line) {
            String location = "line " + line + ", GROUP " + (++groupCount);
            String name = name(node);
            String key = sourceKey(node);
            if (name == null) {
                errors.add(location, "the group has no NAME");
                return;
            }
            if (key == null) {
                errors.add(location, "the group has no GUID or REMOTEID, so it has no stable source key");
                return;
            }
            if (!keys.add(key)) {
                errors.add(location, "the source key " + key + " appears more than once in the file");
                return;
            }
            groups.add(new SourceGroup(name, node.childText("PARENT"), key));
        }

        private void ledger(Node node, int line) {
            String location = "line " + line + ", LEDGER " + (++ledgerCount);
            String name = name(node);
            String key = sourceKey(node);
            if (name == null) {
                errors.add(location, "the ledger has no NAME");
                return;
            }
            if (key == null) {
                errors.add(location, "the ledger has no GUID or REMOTEID, so it has no stable source key");
                return;
            }
            String opening = node.childText("OPENINGBALANCE");
            long openingMinor = 0;
            if (opening != null) {
                Optional<Long> tally = MinorUnits.parse(opening);
                if (tally.isEmpty()) {
                    errors.add(location, "OPENINGBALANCE is not a number with at most 2 decimals");
                    return;
                }
                if (tally.get() == Long.MIN_VALUE) {
                    errors.add(location, "OPENINGBALANCE is too large to convert to a debit-positive amount");
                    return;
                }
                openingMinor = Math.negateExact(tally.get());
            }
            String closing = node.childText("CLOSINGBALANCE");
            Long closingMinor = null;
            if (closing != null) {
                Optional<Long> tally = MinorUnits.parse(closing);
                if (tally.isEmpty()) {
                    errors.add(location, "CLOSINGBALANCE is not a number with at most 2 decimals");
                    return;
                }
                if (tally.get() == Long.MIN_VALUE) {
                    errors.add(location, "CLOSINGBALANCE is too large to convert to a debit-positive amount");
                    return;
                }
                closingMinor = Math.negateExact(tally.get());
            }
            if (!keys.add(key)) {
                errors.add(location, "the source key " + key + " appears more than once in the file");
                return;
            }
            ledgers.add(new SourceLedger(name, node.childText("PARENT"), openingMinor, key, closingMinor,
                    ProfitAndLossLedger.is(name, node.attribute("RESERVEDNAME"))));
        }

        private void voucher(Node node, int line) {
            String number = node.childText("VOUCHERNUMBER");
            String location = "line " + line + ", VOUCHER " + (++voucherCount)
                    + (number == null ? "" : " (number " + number + ")");
            long errorsBefore = errors.size();
            String key = sourceKey(node);
            if (key == null) {
                errors.add(location, "the voucher has no GUID or REMOTEID, so it has no stable source key");
            }
            String type = Optional.ofNullable(node.childText("VOUCHERTYPENAME")).orElse(node.attribute("VCHTYPE"));
            if (type == null) {
                errors.add(location, "the voucher has no VOUCHERTYPENAME");
            }
            LocalDate date = null;
            String rawDate = node.childText("DATE");
            if (rawDate == null) {
                errors.add(location, "the voucher has no DATE");
            } else {
                try {
                    date = LocalDate.parse(rawDate, TALLY_DATE);
                } catch (DateTimeParseException invalid) {
                    errors.add(location, "DATE is not a valid date in the form YYYYMMDD");
                }
            }
            boolean cancelled = "Yes".equalsIgnoreCase(node.childText("ISCANCELLED"));
            List<SourceVoucherLine> lines = new ArrayList<>();
            int entry = 0;
            for (Node child : node.children()) {
                if (!"ALLLEDGERENTRIES.LIST".equals(child.name()) && !"LEDGERENTRIES.LIST".equals(child.name())) {
                    continue;
                }
                entry++;
                line(child, location + ", entry " + entry).ifPresent(lines::add);
            }
            if (lines.isEmpty() && entry == 0 && !cancelled) {
                errors.add(location, "the voucher has no ledger entries");
            }
            if (errors.size() != errorsBefore) {
                return;
            }
            // Tally has no flag of its own for a closing entry, so its voucher type name decides.
            SourceVoucher voucher = new SourceVoucher(key, type, number, date,
                    node.childText("NARRATION"), cancelled, lines, !cancelled && YearEndClosing.isClosingType(type));
            if (!cancelled && voucher.totalDebitMinor() != voucher.totalCreditMinor()) {
                errors.add(location, "debits and credits do not balance: debits " + rupees(voucher.totalDebitMinor())
                        + ", credits " + rupees(voucher.totalCreditMinor()));
                return;
            }
            if (!keys.add(key)) {
                errors.add(location, "the source key " + key + " appears more than once in the file");
                return;
            }
            vouchers.add(voucher);
        }

        private Optional<SourceVoucherLine> line(Node entry, String location) {
            String ledger = entry.childText("LEDGERNAME");
            if (ledger == null) {
                errors.add(location, "the entry has no LEDGERNAME");
                return Optional.empty();
            }
            Optional<Long> amount = MinorUnits.parse(entry.childText("AMOUNT"));
            if (amount.isEmpty()) {
                errors.add(location, "AMOUNT is missing or is not a number with at most 2 decimals");
                return Optional.empty();
            }
            long tally = amount.get();
            String deemedPositive = entry.childText("ISDEEMEDPOSITIVE");
            if (deemedPositive != null && tally != 0) {
                boolean debitFlag = "Yes".equalsIgnoreCase(deemedPositive);
                if (debitFlag != (tally < 0)) {
                    errors.add(location, "ISDEEMEDPOSITIVE disagrees with the sign of AMOUNT");
                    return Optional.empty();
                }
            }
            if (tally == Long.MIN_VALUE) {
                errors.add(location, "AMOUNT is too large to convert to a debit amount");
                return Optional.empty();
            }
            return Optional.of(tally < 0
                    ? new SourceVoucherLine(ledger, Math.negateExact(tally), 0)
                    : new SourceVoucherLine(ledger, 0, tally));
        }

        private static String name(Node node) {
            String name = node.attribute("NAME");
            if (name != null) {
                return name;
            }
            return node.child("NAME.LIST").map(list -> list.childText("NAME")).orElse(node.childText("NAME"));
        }

        private static String sourceKey(Node node) {
            String guid = node.childText("GUID");
            return guid != null ? guid : node.attribute("REMOTEID");
        }

        private static String rupees(long minor) {
            return java.math.BigDecimal.valueOf(minor, 2).toPlainString();
        }

        private static String at(Location location) {
            return location == null ? "file" : "line " + location.getLineNumber() + ", column "
                    + location.getColumnNumber();
        }

        private static void close(XMLStreamReader xml) {
            if (xml != null) {
                try {
                    xml.close();
                } catch (XMLStreamException ignored) {
                    // the underlying reader is closed by try-with-resources
                }
            }
        }
    }
}
