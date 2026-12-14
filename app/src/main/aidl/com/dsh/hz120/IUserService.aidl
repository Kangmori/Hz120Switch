package com.dsh.hz120;

interface IUserService {
    String exec(String command);

    int getUid();

    /**
     * Transacts against the ColorOS {@code oplusscreenmode} service from inside
     * the shell process, where ServiceManager lookup is allowed.
     *
     * @param rateId 0 restores the system default scheduling for that package
     */
    boolean vendorRate(String packageName, int rateId);

    /**
     * True when {@code oplusscreenmode} resolves through ServiceManager.
     * It does not prove that transacts are permitted; the caller treats
     * {@link #vendorRate} results as authoritative.
     */
    boolean vendorAvailable();
}
