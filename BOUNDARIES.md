# What the loggers send to the ECU

The loggers only read. They send these requests and no others:

- the K-line wake and a ping (`FE 72`);
- reads of the live-data tables `0x00`, `0x16`, `0x21`, `0xD0` and `0xD1` (`72 71` and `72 72`);
- two-byte RAM reads (`27 06 00 <address>`), start address `0xFFFF0000`–`0xFFFFBFFE`.

The RAM address range is checked before sending, in both `vfrlog/kwp.py` and `Kwp.kt`. A `.vfrvars` file ([VARS.md](VARS.md)) can name more addresses, within the same range.

There is no code for flashing, writing, erasing, clearing fault codes, restarting or unlocking the ECU, and none may be added.
