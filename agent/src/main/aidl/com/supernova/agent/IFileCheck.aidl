package com.supernova.agent;

// File work and shell processes stop when the originating task is cancelled.
interface IFileCheck {
    boolean active();
}
