package name.abuchen.portfolio.snapshot.security;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.snapshot.ClientSnapshot;
import name.abuchen.portfolio.snapshot.filter.WeightedPositionProjection;
import name.abuchen.portfolio.util.Interval;

public class LazySecurityPerformanceSnapshot
{
    /** Caps the interval at today, leaving out later transactions (#463). */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval)
    {
        return createUncapped(client, converter, interval.capEnd(LocalDate.now()));
    }

    public static LazySecurityPerformanceSnapshot createUncapped(Client client, CurrencyConverter converter,
                    Interval interval)
    {
        var records = new SecurityPerformanceSnapshotBuilder<LazySecurityPerformanceRecord>(client, converter, interval)
                        .create(LazySecurityPerformanceRecord.class);

        return new LazySecurityPerformanceSnapshot(records);
    }

    public static LazySecurityPerformanceSnapshot createForSecuritiesView(Client client, CurrencyConverter converter,
                    Interval interval)
    {
        var capped = interval.capEnd(LocalDate.now());
        var projection = WeightedPositionProjection.forValuation(client, capped.getEnd());
        if (!projection.hasWeightedShares())
            return createUncapped(client, converter, capped);

        var opening = ClientSnapshot.create(client, converter, capped.getStart());
        var closing = ClientSnapshot.createWithProjection(client, converter, capped.getEnd(), null, projection);
        var records = new SecurityPerformanceSnapshotBuilder<LazySecurityPerformanceRecord>(client, converter, capped,
                        projection).create(LazySecurityPerformanceRecord.class, opening, closing);
        return new LazySecurityPerformanceSnapshot(records);
    }

    /** Does not cap the interval: it must match the given valuations. */
    public static LazySecurityPerformanceSnapshot create(Client client, CurrencyConverter converter, Interval interval,
                    ClientSnapshot valuationAtStart, ClientSnapshot valuationAtEnd)
    {
        var projection = WeightedPositionProjection.forValuation(client, interval.getEnd());
        var records = new SecurityPerformanceSnapshotBuilder<LazySecurityPerformanceRecord>(client, converter, interval,
                        projection).create(LazySecurityPerformanceRecord.class, valuationAtStart, valuationAtEnd);

        return new LazySecurityPerformanceSnapshot(records);
    }

    private List<LazySecurityPerformanceRecord> records;

    private LazySecurityPerformanceSnapshot(List<LazySecurityPerformanceRecord> records)
    {
        this.records = records;
    }

    public List<LazySecurityPerformanceRecord> getRecords()
    {
        return records;
    }

    public Optional<LazySecurityPerformanceRecord> getRecord(Security security)
    {
        return records.stream().filter(r -> security.equals(r.getSecurity())).findAny();
    }
}
