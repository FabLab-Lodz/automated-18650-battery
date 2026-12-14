package pl.fablablodz.thebrain.batterypack;

import org.springframework.stereotype.Service;

@Service
class BatteryPackState {
    private final CapacityStore store;
    BatteryPackState(CapacityStore store) { this.store = store; }

    // store.all() or store.recent(50)
//    double meanIr(List<CapacityRecord> rs) {
//        return rs.stream().mapToInt(CapacityRecord::irMohms).average().orElse(0);
//    }
}
