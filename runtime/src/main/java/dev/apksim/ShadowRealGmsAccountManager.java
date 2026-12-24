package dev.apksim;

import android.accounts.AccountManager;
import org.robolectric.annotation.Implements;

/**
 * --play-services real: AccountManager as the framework has it, talking to {@link RealGmsAccounts} over the "account"
 * binder. In place of Robolectric's shadow, which keeps accounts in memory, binds no authenticator and leaves the calls
 * it lacks on a null service.
 */
@Implements(AccountManager.class)
public class ShadowRealGmsAccountManager {}
