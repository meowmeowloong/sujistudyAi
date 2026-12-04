package com.sujistudy.videoimport;

import java.net.InetAddress;
import java.net.UnknownHostException;

@FunctionalInterface
interface HostAddressResolver {

    InetAddress[] resolve(String host) throws UnknownHostException;
}
