package com.sujistudy.ilearn;

import java.net.InetAddress;
import java.net.UnknownHostException;

@FunctionalInterface
interface HostAddressResolver {

    InetAddress[] resolve(String host) throws UnknownHostException;
}
