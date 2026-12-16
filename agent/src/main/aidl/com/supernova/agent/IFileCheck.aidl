package com.supernova.agent;

// Long scans and copies stop when the originating task is cancelled.
interface IFileCheck {
    boolean active();
}
