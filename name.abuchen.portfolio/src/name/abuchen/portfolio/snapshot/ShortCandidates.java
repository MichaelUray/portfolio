package name.abuchen.portfolio.snapshot;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

import name.abuchen.portfolio.model.Portfolio;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityEvent;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.Values;

public final class ShortCandidates
{
    public record Classification(boolean candidate, Optional<LegacySplitBalance> warning)
    {
    }

    private ShortCandidates()
    {
    }

    public record LegacySplitBalance(Portfolio portfolio, LocalDate date, LocalDate splitDate, BigInteger bookedShares)
    {
        private static final Comparator<LegacySplitBalance> BY_DATE = Comparator.comparing(LegacySplitBalance::date)
                        .thenComparing(balance -> balance.portfolio().getUUID());
    }

    private record Split(LocalDate date, BigDecimal multiplier)
    {
        private static final BigDecimal MAX_MULTIPLIER = new BigDecimal(BigInteger.ONE.shiftLeft(Long.SIZE + 1));

        private static List<Split> of(Security security)
        {
            return security.streamEvents().filter(e -> e.getType() == SecurityEvent.Type.STOCK_SPLIT)
                            .map(Split::of).toList();
        }

        private static Split of(SecurityEvent event)
        {
            var date = Optional.ofNullable(event.getDate()).orElse(LocalDate.MAX);
            try
            {
                var ratio = event.getDetails() == null ? new String[0] : event.getDetails().split(":", -1); //$NON-NLS-1$
                if (ratio.length == 2)
                {
                    var numerator = new BigDecimal(ratio[0]);
                    var denominator = new BigDecimal(ratio[1]);
                    if (numerator.signum() > 0 && denominator.signum() > 0
                                    && numerator.compareTo(denominator.multiply(MAX_MULTIPLIER)) < 0)
                    {
                        var rounded = numerator.divide(denominator, 0, RoundingMode.CEILING);
                        return new Split(date, rounded);
                    }
                }
            }
            catch (IllegalArgumentException | ArithmeticException ignored)
            {
                // An unusable ratio leaves rounding indeterminate.
            }
            return new Split(date, MAX_MULTIPLIER);
        }
    }

    record Rounding(BigDecimal error, LocalDate splitDate)
    {
        private static final Rounding NONE = new Rounding(BigDecimal.ZERO, LocalDate.MIN);
        private static final MathContext UPPER_BOUND = new MathContext(24, RoundingMode.CEILING);
        private static final BigDecimal HALF_RAW_SHARE = new BigDecimal("0.5"); //$NON-NLS-1$
        private static final BigDecimal DECIMAL_ERROR = BigDecimal.ONE.scaleByPowerOfTen(1 - Values.MC.getPrecision());
        private static final BigDecimal MINIMUM_PRECISION = BigDecimal.ONE.subtract(DECIMAL_ERROR);

        private static Rounding of(List<Split> splits, LocalDate date, BigInteger shares)
        {
            var absolute = BigDecimal.ZERO;
            var relative = BigDecimal.ZERO;
            var latestSplit = LocalDate.MIN;
            for (var split : splits)
            {
                if (!date.isBefore(split.date()))
                    continue;

                absolute = absolute.multiply(split.multiplier(), UPPER_BOUND);
                // A stored split does not reveal whether bookings were adjusted.
                // The bound covers decimal division and rounding to raw shares.
                relative = relative.add(DECIMAL_ERROR).divide(MINIMUM_PRECISION, UPPER_BOUND);
                absolute = absolute.add(HALF_RAW_SHARE.multiply(BigDecimal.ONE.add(relative)), UPPER_BOUND);
                var splitDate = LocalDate.MAX.equals(split.date()) ? date : split.date();
                latestSplit = later(latestSplit, splitDate);
            }

            if (relative.signum() == 0)
                return NONE;

            var magnitude = new BigDecimal(shares.abs());
            return new Rounding(absolute.add(relative.multiply(magnitude), UPPER_BOUND), latestSplit);
        }

        private Rounding add(Rounding other)
        {
            return new Rounding(error.add(other.error, UPPER_BOUND), later(splitDate, other.splitDate));
        }

        boolean isUncertain(BigInteger booked, boolean hasDisposal)
        {
            if (!hasDisposal || error.signum() == 0)
                return false;

            var position = new BigDecimal(booked);
            return position.compareTo(error.negate()) >= 0 && position.compareTo(error) < 0;
        }

        private static LocalDate later(LocalDate a, LocalDate b)
        {
            return a.isAfter(b) ? a : b;
        }
    }

    private record Balance(BigInteger booked, Rounding rounding, boolean hasDisposal)
    {
        private static final Balance ZERO = new Balance(BigInteger.ZERO, Rounding.NONE, false);

        private Balance add(Balance change)
        {
            return new Balance(booked.add(change.booked), rounding.add(change.rounding), hasDisposal || change.hasDisposal);
        }

        private boolean isShort()
        {
            return booked.signum() < 0;
        }
    }

    public record History(LocalDate firstShort, LocalDate firstAmbiguousNegative, Optional<LegacySplitBalance> warning)
    {
        public boolean isCandidateAt(LocalDate date)
        {
            return firstShort != null && !date.isBefore(firstShort)
                            && (firstAmbiguousNegative == null || date.isBefore(firstAmbiguousNegative));
        }

        public boolean hasCandidate()
        {
            return firstShort != null && isCandidateAt(firstShort);
        }
    }

    public static Classification classify(Security security, List<TransactionPair<?>> transactions)
    {
        var history = history(security, transactions);
        return new Classification(history.isCandidateAt(LocalDate.MAX), history.warning());
    }

    public static History history(Security security, List<TransactionPair<?>> transactions)
    {
        var splits = Split.of(security);
        var byDepot = new HashMap<Portfolio, NavigableMap<LocalDate, Balance>>();
        for (var pair : transactions)
        {
            if (!(pair.getTransaction() instanceof PortfolioTransaction transaction) || transaction.getDateTime() == null)
                continue;

            var date = transaction.getDateTime().toLocalDate();
            var shares = BigInteger.valueOf(transaction.getShares());
            var rounding = splits.isEmpty() ? Rounding.NONE : Rounding.of(splits, date, shares);
            if (shares.signum() == 0 && rounding.error().signum() == 0)
                continue;

            boolean disposal = transaction.getType().isLiquidation();
            var movement = new Balance(disposal ? shares.negate() : shares, rounding, disposal);
            var days = byDepot.computeIfAbsent((Portfolio) pair.getOwner(), key -> new TreeMap<>());
            days.merge(date, movement, Balance::add);
        }

        LocalDate firstShort = null;
        LocalDate firstAmbiguousNegative = null;
        LegacySplitBalance warning = null;
        for (var depot : byDepot.entrySet())
        {
            var balance = Balance.ZERO;
            for (var dailyChange : depot.getValue().entrySet())
            {
                balance = balance.add(dailyChange.getValue());
                var date = dailyChange.getKey();
                if (balance.isShort() && (firstShort == null || date.isBefore(firstShort)))
                    firstShort = date;
                if (balance.rounding().isUncertain(balance.booked(), balance.hasDisposal()))
                {
                    if (balance.isShort() && (firstAmbiguousNegative == null || date.isBefore(firstAmbiguousNegative)))
                        firstAmbiguousNegative = date;
                    var possible = new LegacySplitBalance(depot.getKey(), dailyChange.getKey(),
                                    balance.rounding().splitDate(), balance.booked());
                    if (warning == null || LegacySplitBalance.BY_DATE.compare(possible, warning) < 0)
                        warning = possible;
                }
            }
        }

        // A potentially negative rounding remainder must retain the official path throughout the history.
        return new History(firstShort, firstAmbiguousNegative, Optional.ofNullable(warning));
    }
}
