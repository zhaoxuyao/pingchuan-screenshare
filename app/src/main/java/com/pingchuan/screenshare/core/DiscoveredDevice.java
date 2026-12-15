package com.pingchuan.screenshare.core;

/**
 * UDP 发现到的一台接收端设备（纯 Java）。
 * equals/hashCode 按 host:port（同一设备两次回复视为同一项，即使名字或 busy 状态变化）。
 */
public final class DiscoveredDevice {
    public final String name;
    public final String host;
    public final int port;
    public final boolean busy;

    public DiscoveredDevice(String name, String host, int port, boolean busy) {
        this.name = name == null ? "" : name;
        this.host = host == null ? "" : host;
        this.port = port;
        this.busy = busy;
    }

    /** host:port，用于去重。 */
    public String key() {
        return host + ":" + port;
    }

    @Override
    public String toString() {
        return "DiscoveredDevice{name='" + name + "', host='" + host + "', port=" + port
                + ", busy=" + busy + "}";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DiscoveredDevice)) {
            return false;
        }
        DiscoveredDevice other = (DiscoveredDevice) o;
        return port == other.port && host.equals(other.host);
    }

    @Override
    public int hashCode() {
        return 31 * host.hashCode() + port;
    }
}
