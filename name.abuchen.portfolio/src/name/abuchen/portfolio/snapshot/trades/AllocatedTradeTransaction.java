package name.abuchen.portfolio.snapshot.trades;

import name.abuchen.portfolio.model.PortfolioTransaction;
import name.abuchen.portfolio.model.TransactionPair;
import name.abuchen.portfolio.money.CurrencyConverter;
import name.abuchen.portfolio.money.Money;

/** Retains the original booking with independently allocated net and gross amounts. */
/* package */ final class AllocatedTradeTransaction extends TransactionPair<PortfolioTransaction>
{
    private final Money amount;
    private final Money gross;
    private final Money bookedGross;

    AllocatedTradeTransaction(TransactionPair<PortfolioTransaction> pair, Money amount, Money gross,
                    Money bookedGross)
    {
        super(pair.getOwner(), pair.getTransaction());
        this.amount = amount;
        this.gross = gross;
        this.bookedGross = bookedGross;
    }

    static Money amountOf(TransactionPair<PortfolioTransaction> pair, CurrencyConverter converter)
    {
        return pair instanceof AllocatedTradeTransaction leg ? leg.amount
                        : pair.getTransaction().getMonetaryAmount(converter);
    }

    static Money bookedGrossOf(TransactionPair<PortfolioTransaction> pair)
    {
        return pair instanceof AllocatedTradeTransaction leg ? leg.bookedGross : pair.getTransaction().getGrossValue();
    }

    static Money grossOf(TransactionPair<PortfolioTransaction> pair, CurrencyConverter converter)
    {
        return pair instanceof AllocatedTradeTransaction leg ? leg.gross
                        : pair.getTransaction().getGrossValue(converter);
    }
}
