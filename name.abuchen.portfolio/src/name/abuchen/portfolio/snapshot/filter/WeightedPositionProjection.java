package name.abuchen.portfolio.snapshot.filter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.PortfolioTransaction.Type;
import name.abuchen.portfolio.model.PortfolioTransferEntry;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.snapshot.trades.TradeCollector;

public final class WeightedPositionProjection
{
    private static final class RoundedBooking extends PortfolioTransaction
    {
        private final boolean shortSide;

        private RoundedBooking(Type type, boolean shortSide)
        {
            super(type);
            this.shortSide = shortSide;
        }
    }

    private static final class Booking
    {
        private final TransactionPair<PortfolioTransaction> origin;
        private final List<PortfolioTransaction> legs = new ArrayList<>();
        private BigDecimal quantity = BigDecimal.ZERO;
        private BigDecimal weight = BigDecimal.ZERO;
        private long shares;
        private boolean shortSide;

        private Booking(Portfolio portfolio, PortfolioTransaction original)
        {
            this.origin = new TransactionPair<>(portfolio, original);
        }

        private TransactionPair<PortfolioTransaction> orderingLeg()
        {
            var leg = legs.stream().filter(t -> t.getCrossEntry() instanceof PortfolioTransferEntry).findFirst()
                            .orElse(legs.getFirst());
            return new TransactionPair<>(origin.getOwner(), leg);
        }
    }

    private record TransferLeg(PortfolioTransaction common, BigDecimal excessWeight)
    {
    }

    private static final class Balance
    {
        private BigDecimal exact = BigDecimal.ZERO;
        private BigDecimal booked = BigDecimal.ZERO;

        private long move(Booking booking)
        {
            boolean purchase = booking.origin.getTransaction().getType().isPurchase();
            var before = exact;
            exact = purchase ? exact.add(booking.quantity) : exact.subtract(booking.quantity);
            booking.shortSide = (purchase ? before : exact).signum() < 0;
            var movement = rounded(exact).subtract(booked);
            return (purchase ? movement : movement.negate()).max(BigDecimal.ZERO).longValueExact();
        }

        private void record(Booking booking)
        {
            var shares = BigDecimal.valueOf(booking.shares);
            booked = booking.origin.getTransaction().getType().isPurchase() ? booked.add(shares)
                            : booked.subtract(shares);
        }
    }

    private final ReadOnlyClient view;
    private final Predicate<Security> shortCandidate;
    private final LocalDate effectiveThrough;
    private final Map<Portfolio, List<PortfolioTransaction>> portfolios = new IdentityHashMap<>();
    private final Map<PortfolioTransaction, PortfolioTransaction> originals = new IdentityHashMap<>();
    private final Map<PortfolioTransaction, PortfolioTransaction> viewLegs = new IdentityHashMap<>();
    private boolean adjusted;

    public static WeightedPositionProjection forValuation(Client client, LocalDate date)
    {
        return new WeightedPositionProjection(client,
                        security -> client instanceof ReadOnlyClient view && view.isWeightedShortAt(security, date), date);
    }

    public static WeightedPositionProjection forValuation(Client client)
    {
        return new WeightedPositionProjection(client,
                        security -> true);
    }

    public boolean hasWeightedShares()
    {
        return !portfolios.isEmpty();
    }

    public boolean hasWeightedShares(Security security)
    {
        return view != null && shortCandidate.test(security) && view.hasWeightedShares(security);
    }

    public WeightedPositionProjection(Client client, Predicate<Security> shortCandidate)
    {
        this(client, shortCandidate, LocalDate.MAX);
    }

    private WeightedPositionProjection(Client client, Predicate<Security> shortCandidate, LocalDate effectiveThrough)
    {
        this.view = client instanceof ReadOnlyClient readOnly ? readOnly : null;
        this.shortCandidate = shortCandidate;
        this.effectiveThrough = effectiveThrough;
        if (view == null || !view.hasWeightedShares())
            return;

        var byTransferLeg = new IdentityHashMap<PortfolioTransaction, Booking>();
        var byPortfolio = new LinkedHashMap<Portfolio, List<Booking>>();
        for (var portfolio : client.getPortfolios())
            collect(portfolio, byPortfolio, byTransferLeg);

        var transfers = allocateTransfers(byPortfolio, byTransferLeg);

        byPortfolio.forEach((portfolio, bookings) -> {
            var replacements = new IdentityHashMap<PortfolioTransaction, List<PortfolioTransaction>>();
            for (var booking : bookings)
                allocate(booking, transfers, replacements);

            var projected = new ArrayList<PortfolioTransaction>();
            for (var leg : portfolio.getTransactions())
                projected.addAll(replacements.getOrDefault(leg, List.of(leg)));

            portfolios.put(portfolio, projected);
            adjusted |= !projected.equals(portfolio.getTransactions());
        });
    }

    private void collect(Portfolio portfolio,
                    Map<Portfolio, List<Booking>> byPortfolio, Map<PortfolioTransaction, Booking> byTransferLeg)
    {
        var groups = new LinkedHashMap<PortfolioTransaction, Booking>();
        for (var leg : portfolio.getTransactions())
        {
            if (!hasWeightedShares(leg.getSecurity()) || leg.getDateTime().toLocalDate().isAfter(effectiveThrough))
                continue;

            var exact = view.weightedShares(leg);
            var original = exact == null ? leg : exact.original();
            var group = groups.computeIfAbsent(original, transaction -> new Booking(portfolio, transaction));
            group.legs.add(leg);
            group.quantity = group.quantity.add(exact == null ? BigDecimal.valueOf(leg.getShares()) : exact.quantity());
            group.weight = group.weight.add(exact == null ? Classification.ONE_HUNDRED_PERCENT_BD : exact.weight());
            if (leg.getCrossEntry() instanceof PortfolioTransferEntry)
                byTransferLeg.put(leg, group);
        }
        if (groups.isEmpty())
            return;

        byPortfolio.put(portfolio, new ArrayList<>(groups.values()));
    }

    private Map<PortfolioTransaction, TransferLeg> allocateTransfers(Map<Portfolio, List<Booking>> byPortfolio,
                    Map<PortfolioTransaction, Booking> byTransferLeg)
    {
        var transfers = new IdentityHashMap<PortfolioTransaction, TransferLeg>();
        var positions = new HashMap<Portfolio, Map<Security, Balance>>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Booking, Boolean>());
        var order = new IdentityHashMap<Booking, TransactionPair<PortfolioTransaction>>();
        byPortfolio.values().forEach(bookings -> bookings.forEach(booking -> order.put(booking, booking.orderingLeg())));
        var chronological = byPortfolio.values().stream().flatMap(List::stream)
                        .sorted(Comparator.comparing(order::get, TradeCollector.BY_DATE_AND_TYPE)).toList();
        for (var booking : chronological)
        {
            if (!seen.add(booking))
                continue;

            var balance = position(positions, booking);
            booking.shares = balance.move(booking);
            for (var leg : booking.legs)
            {
                if (!(leg.getCrossEntry() instanceof PortfolioTransferEntry transfer))
                    continue;

                var source = byTransferLeg.get(transfer.getSourceTransaction());
                var target = byTransferLeg.get(transfer.getTargetTransaction());
                var other = booking == source ? target : source;
                if (other == null || !seen.add(other))
                    continue;

                var otherBalance = position(positions, other);
                other.shares = otherBalance.move(other);
                if (source.quantity.compareTo(target.quantity) == 0)
                {
                    // Internal transfers preserve the rounded total; the destination takes any share remainder.
                    target.shares = source.shares;
                }
                allocateTransfer(transfer, source, target, transfers);
                otherBalance.record(other);
            }
            balance.record(booking);
        }
        return transfers;
    }

    private static Balance position(Map<Portfolio, Map<Security, Balance>> positions, Booking booking)
    {
        var portfolio = (Portfolio) booking.origin.getOwner();
        return positions.computeIfAbsent(portfolio, ignored -> new HashMap<>())
                        .computeIfAbsent(booking.origin.getTransaction().getSecurity(), ignored -> new Balance());
    }

    private void allocateTransfer(PortfolioTransferEntry transfer, Booking source, Booking target,
                    Map<PortfolioTransaction, TransferLeg> transfers)
    {
        // Use the original legs’ final weights, not weights from intermediate projections.
        var commonWeight = source.weight.min(target.weight);
        long commonShares = Math.min(source.shares, target.shares);
        long commonAmount = ClientFilterHelper.value(source.origin.getTransaction().getAmount(), commonWeight);
        var outgoing = transfer.getSourceTransaction();
        var incoming = transfer.getTargetTransaction();
        var common = transfer;
        if (outgoing.getShares() != commonShares || incoming.getShares() != commonShares
                        || outgoing.getAmount() != commonAmount || incoming.getAmount() != commonAmount)
        {
            common = new PortfolioTransferEntry(transfer.getSourcePortfolio(), transfer.getTargetPortfolio());
            copyTransferLeg(outgoing, common.getSourceTransaction(), commonShares, commonAmount);
            copyTransferLeg(incoming, common.getTargetTransaction(), commonShares, commonAmount);
        }
        transfers.put(outgoing, new TransferLeg(common.getSourceTransaction(), source.weight.subtract(commonWeight)));
        transfers.put(incoming, new TransferLeg(common.getTargetTransaction(), target.weight.subtract(commonWeight)));
    }

    private void allocate(Booking booking, Map<PortfolioTransaction, TransferLeg> transfers,
                    Map<PortfolioTransaction, List<PortfolioTransaction>> replacements)
    {
        var link = booking.legs.stream().filter(t -> t.getCrossEntry() instanceof PortfolioTransferEntry).findFirst();
        if (link.isPresent())
        {
            var originalLink = link.get();
            var settlement = transfers.get(originalLink);
            if (settlement != null)
                allocateTransferBooking(booking, originalLink, settlement, replacements);
            return;
        }

        var original = booking.origin.getTransaction();
        if (original.getType() == Type.TRANSFER_IN || original.getType() == Type.TRANSFER_OUT)
        {
            allocateExternalTransfer(booking, replacements);
            return;
        }

        long available = booking.shares;
        for (int i = 0; i < booking.legs.size(); i++)
        {
            var leg = booking.legs.get(i);
            long shares = i + 1 == booking.legs.size() ? available : Math.min(available, leg.getShares());
            available -= shares;
            var exact = view.weightedShares(leg);
            boolean roundedToZero = shares == 0 && exact != null && exact.quantity().signum() > 0;
            if (shares != leg.getShares() || roundedToZero)
            {
                var copy = roundedToZero ? new RoundedBooking(leg.getType(), booking.shortSide)
                                : new PortfolioTransaction(leg.getType());
                copyFields(leg, copy, shares, leg.getAmount());
                copy.addUnits(leg.getUnits());
                originals.put(copy, priceSource(leg));
                viewLegs.put(copy, leg);
                replacements.put(leg, List.of(copy));
            }
        }
    }

    private void allocateTransferBooking(Booking booking, PortfolioTransaction link, TransferLeg settlement,
                    Map<PortfolioTransaction, List<PortfolioTransaction>> replacements)
    {
        var weight = settlement.excessWeight();
        long remaining = booking.shares - settlement.common().getShares();
        var projected = new ArrayList<PortfolioTransaction>();
        projected.add(settlement.common());
        if (remaining > 0 || weight.signum() > 0)
        {
            var visible = booking.legs.stream().filter(leg -> leg != link).findFirst().orElse(link);
            projected.add(transferDelivery(booking, visible, remaining, weight));
        }
        booking.legs.forEach(leg -> replacements.put(leg, List.of()));
        replacements.put(link, projected);
    }

    private void allocateExternalTransfer(Booking booking, Map<PortfolioTransaction, List<PortfolioTransaction>> replacements)
    {
        var visible = booking.legs.getFirst();
        if (booking.legs.size() == 1 && view.weightedShares(visible) == null)
            return;

        booking.legs.forEach(leg -> replacements.put(leg, List.of()));
        replacements.put(visible, List.of(transferDelivery(booking, visible, booking.shares, booking.weight)));
    }

    private PortfolioTransaction transferDelivery(Booking booking, PortfolioTransaction visible, long shares,
                    BigDecimal weight)
    {
        var original = booking.origin.getTransaction();
        var direction = original.getType().isPurchase() ? Type.DELIVERY_INBOUND : Type.DELIVERY_OUTBOUND;
        var delivery = shares == 0 && weight.signum() > 0 ? new RoundedBooking(direction, booking.shortSide)
                        : new PortfolioTransaction(direction);
        copyFields(original, delivery, shares, ClientFilterHelper.value(original.getAmount(), weight));
        if (weight.signum() > 0)
            original.getUnits().forEach(unit -> delivery.addUnit(ClientFilterHelper.value(unit, weight)));
        originals.put(delivery, original);
        viewLegs.put(delivery, visible);
        return delivery;
    }

    private void copyTransferLeg(PortfolioTransaction original, PortfolioTransaction copy, long shares, long amount)
    {
        copyFields(original, copy, shares, amount);
        copy.addUnits(original.getUnits());
        originals.put(copy, priceSource(original));
        viewLegs.put(copy, original);
    }

    private static void copyFields(PortfolioTransaction original, PortfolioTransaction copy, long shares, long amount)
    {
        copy.setDateTime(original.getDateTime());
        copy.setCurrencyCode(original.getCurrencyCode());
        copy.setSecurity(original.getSecurity());
        copy.setShares(shares);
        copy.setAmount(amount);
        copy.setNote(original.getNote());
        copy.setSource(original.getSource());
        copy.setUpdatedAt(original.getUpdatedAt());
    }

    private static BigDecimal rounded(BigDecimal quantity)
    {
        return quantity.setScale(0, RoundingMode.HALF_EVEN);
    }

    public List<PortfolioTransaction> transactions(Portfolio portfolio)
    {
        return portfolios.getOrDefault(portfolio, portfolio.getTransactions());
    }

    public PortfolioTransaction valuationPriceSource(PortfolioTransaction booking)
    {
        return hasWeightedShares(booking.getSecurity()) ? priceSource(booking) : booking;
    }

    public PortfolioTransaction priceSource(PortfolioTransaction booking)
    {
        if (view == null || !hasWeightedShares(booking.getSecurity()))
            return booking;

        var original = originals.get(booking);
        if (original != null)
            return original;
        var exact = view.weightedShares(booking);
        return exact == null ? ReadOnlyClient.getSplitPriceSource(view, booking) : exact.original();
    }

    public boolean hasAdjustments()
    {
        return adjusted;
    }

    public PortfolioTransaction viewLeg(PortfolioTransaction booking)
    {
        return viewLegs.getOrDefault(booking, booking);
    }

    public static boolean isShortCash(PortfolioTransaction booking)
    {
        return booking instanceof RoundedBooking rounded && rounded.shortSide;
    }

    public static boolean isRoundedToZero(PortfolioTransaction booking)
    {
        return booking instanceof RoundedBooking && booking.getShares() == 0;
    }
}
