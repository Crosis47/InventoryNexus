package org.mvplugins.multiverse.inventories.handleshare;

import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.share.Shares;

import java.util.LinkedList;
import java.util.List;

public final class AffectedProfiles {

    private final List<PersistingProfile> writeProfiles = new LinkedList<>();
    private final List<PersistingProfile> readProfiles = new LinkedList<>();
    private final Shares sharesToRead = Sharables.noneOf();
    private final ProfileOwnership ownership;
    private final boolean modeOnly;

    AffectedProfiles(ProfileOwnership ownership, boolean modeOnly) {
        this.ownership = ownership;
        this.modeOnly = modeOnly;
    }

    /**
     * @param profileKey The profile key that will need data saved to.
     * @param shares  What from this group needs to be saved.
     */
    void addWriteProfile(ProfileKey profileKey, Shares shares) {
        addProfile(writeProfiles, profileKey, shares, false);
    }

    /**
     * @param profileKey The profile key that will need data loaded from.
     * @param shares  What from this group needs to be loaded.
     */
    void addReadProfile(ProfileKey profileKey, Shares shares) {
        addProfile(readProfiles, profileKey, shares, true);
    }

    void addResolvedProfiles(List<PersistingProfile> profiles, boolean reading) {
        for (var profile : profiles) {
            addResolvedProfile(reading ? readProfiles : writeProfiles, profile.getProfileKey(), profile.getShares(), reading);
        }
    }

    private void addProfile(List<PersistingProfile> profiles, ProfileKey key, Shares shares, boolean reading) {
        Shares common = ownership.sharedInAllModes(key);
        common.retainAll(shares);
        Shares separated = Sharables.fromShares(shares);
        separated.removeAll(common);
        if (!modeOnly && key.getProfileType().equals(ProfileTypes.getDefault())) {
            separated.addAll(common);
        } else if (!modeOnly && !common.isEmpty()) {
            addResolvedProfile(profiles, key.forProfileType(ProfileTypes.getDefault()), common, reading);
        }
        addResolvedProfile(profiles, key, separated, reading);
    }

    private void addResolvedProfile(List<PersistingProfile> profiles, ProfileKey key, Shares shares, boolean reading) {
        if (shares.isEmpty()) {
            return;
        }
        profiles.add(new PersistingProfile(shares, key));
        if (reading) {
            sharesToRead.addAll(shares);
        }
    }

    public List<PersistingProfile> getWriteProfiles() {
        return writeProfiles;
    }

    public List<PersistingProfile> getReadProfiles() {
        return readProfiles;
    }

    boolean isShareToRead(Sharable<?> sharable) {
        return sharesToRead.contains(sharable);
    }
}
