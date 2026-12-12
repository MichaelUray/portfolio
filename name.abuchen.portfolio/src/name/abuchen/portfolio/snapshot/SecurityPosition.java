package name.abuchen.portfolio.snapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import name.abuchen.portfolio.model.Classification;
import name.abuchen.portfolio.model.InvestmentVehicle;
import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.Security;
import name.abuchen.portfolio.model.SecurityPrice;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;

public class SecurityPosition
{
    private final InvestmentVehicle investment;
    private final CurrencyConverter converter;
    private final SecurityPrice price;
    private final long shares;
    private final long precedingShares;
    private final List<PortfolioTransaction> transactions;

    private SecurityPosition(InvestmentVehicle investment, CurrencyConverter converter, SecurityPrice price,
                    long shares, List<PortfolioTransaction> transactions)
    {
        this(investment, converter, price, shares, transactions, 0);
    }

    private SecurityPosition(InvestmentVehicle investment, CurrencyConverter converter, SecurityPrice price,
                    long shares, List<PortfolioTransaction> transactions, long precedingShares)
    {
        this.investment = investment;
        this.converter = converter;
        this.price = price;
        this.shares = shares;
        this.transactions = transactions;
        this.precedingShares = precedingShares;
    }

    public SecurityPosition(AccountSnapshot snapshot)
    {
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(snapshot.getAccount());

        this.investment = snapshot.getAccount();
        this.converter = snapshot.getCurrencyConverter().with(investment.getCurrencyCode());
        this.price = new SecurityPrice(snapshot.getTime(),
                        snapshot.getUnconvertedFunds().getAmount() * Values.Quote.factorToMoney());
        this.shares = Values.Share.factor();
        this.transactions = new ArrayList<>();
        this.precedingShares = 0;
    }

    public SecurityPosition(Security security, CurrencyConverter converter, SecurityPrice price,
                    List<PortfolioTransaction> transactions)
    {
        Objects.requireNonNull(security);
        Objects.requireNonNull(converter);
        Objects.requireNonNull(price);

        this.investment = security;
        this.converter = converter.with(investment.getCurrencyCode());
        this.price = price;
        this.shares = transactions.stream().mapToLong(t -> {
            switch (t.getType())
            {
                case BUY:
                case TRANSFER_IN:
                case DELIVERY_INBOUND:
                    return t.getShares();
                case SELL:
                case TRANSFER_OUT:
                case DELIVERY_OUTBOUND:
                    return -t.getShares();
                default:
                    throw new UnsupportedOperationException();
            }
        }).sum();
        this.transactions = new ArrayList<>(transactions);
        this.precedingShares = 0;
    }

    public Security getSecurity()
    {
        return investment instanceof Security security ? security : null;
    }

    public InvestmentVehicle getInvestmentVehicle()
    {
        return investment;
    }

    public SecurityPrice getPrice()
    {
        return price;
    }

    public long getShares()
    {
        return shares;
    }

    /** Uses the shared quote so rounding assigns any residual cent to one portfolio. */
    public SecurityPosition withJointValuation(SecurityPrice jointPrice, long previousShares)
    {
        return new SecurityPosition(investment, converter, jointPrice, shares, transactions, previousShares);
    }

    public Money calculateValue()
    {
        long amount = valueOf(shares + precedingShares);
        if (precedingShares != 0)
            amount -= valueOf(precedingShares);
        return Money.of(investment.getCurrencyCode(), amount);
    }

    private long valueOf(long quantity)
    {
        return BigDecimal.valueOf(quantity) //
                        .movePointLeft(Values.Share.precision())
                        .multiply(BigDecimal.valueOf(price.getValue()), Values.MC)
                        .movePointLeft(Values.Quote.precisionDeltaToMoney()) //
                        .setScale(0, RoundingMode.HALF_UP).longValue();
    }

    public static SecurityPosition split(SecurityPosition position, int weight)
    {
        List<PortfolioTransaction> splitTransactions = new ArrayList<>(position.transactions.size());

        BigDecimal bdWeight = BigDecimal.valueOf(weight);

        for (PortfolioTransaction t : position.transactions)
        {
            PortfolioTransaction t2 = new PortfolioTransaction();
            t2.setDateTime(t.getDateTime());
            t2.setSecurity(t.getSecurity());
            t2.setType(t.getType());
            t2.setCurrencyCode(t.getCurrencyCode());

            t2.setAmount(BigDecimal.valueOf(t.getAmount()) //
                            .multiply(bdWeight, Values.MC) //
                            .divide(Classification.ONE_HUNDRED_PERCENT_BD, Values.MC)
                            .setScale(0, RoundingMode.HALF_DOWN).longValue());

            t2.setShares(BigDecimal.valueOf(t.getShares()) //
                            .multiply(bdWeight, Values.MC) //
                            .divide(Classification.ONE_HUNDRED_PERCENT_BD, Values.MC)
                            .setScale(0, RoundingMode.HALF_DOWN).longValue());

            t.getUnits().forEach(u -> t2.addUnit(u.split(weight / (double) Classification.ONE_HUNDRED_PERCENT)));

            splitTransactions.add(t2);
        }

        long newShares = BigDecimal.valueOf(position.shares) //
                        .multiply(bdWeight, Values.MC) //
                        .divide(Classification.ONE_HUNDRED_PERCENT_BD, Values.MC) //
                        .setScale(0, RoundingMode.HALF_DOWN).longValue();

        return new SecurityPosition(position.investment, position.converter, position.price, newShares,
                        splitTransactions);
    }
}
