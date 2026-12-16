# Custom RAM variables: `.vfrvars` files

The loggers know the stock image's RAM variables. If your ECU runs a modified image, describe its own variables in a `.vfrvars` file. No rebuild is needed, and the PC and the phone use the same file.

The file is JSON. [tests/example.vfrvars](tests/example.vfrvars) is a complete example with made-up addresses.

```json
{
 "type": "vfrvars",
 "version": 1,
 "name": "My image",
 "variables": [
  {"group": "My image", "name": "speed", "address": "0xFFFFA010", "kind": "s16", "scale": 0.0078125, "unit": "km/h", "note": "filtered speed"}
 ],
 "presets": [
  {"name": "Speed only", "interval_s": 0, "variables": ["My image/speed"]}
 ]
}
```

## Variables

| Key | Needed | Meaning |
| --- | --- | --- |
| `group` | yes | Heading in the variable list. Letters, digits, spaces and `()/_+&-`, at most 40. |
| `name` | yes | Letters, digits and `_`, at most 40. The recording column is `ram.<name>`. |
| `address` | yes | `"0xFFFF0000"` to `"0xFFFFBFFF"`, as text with 8 hex digits. |
| `kind` | yes | `u8` `s8` `u16` `s16` `u32` `s32`, big-endian. 32-bit variables take two reads. |
| `scale`, `add` | no | Shown value = raw × scale + add. Default 1 and 0. |
| `unit`, `note` | no | Text, at most 12 and 300 characters. |
| `fmt` | no | Number of decimals: `"%.0f"` to `"%.6f"`. Default 0 decimals without scale/add, else 2. |
| `sim` | no | Raw value the simulator answers. Default 0. |

`presets` is optional. On the phone each preset is a button on the Tables & RAM screen that turns every table off and reads only those variables. The PC logger checks presets but has no buttons for them.

A file is used whole or not at all: any mistake is reported and nothing changes. Two groups that start with the same word cannot share a variable name.

## Using the file

- **PC:** save it as `custom.vfrvars` next to `gui.py` and restart the logger.
- **Phone:** tap the file in WhatsApp, Google Drive or the Files app and choose **VFR Logger: use variables**. It always replaces the file the app was using. You can also use **Share**, or **Tables & RAM → Import…**.
  - While connected, the new file is stored and takes effect after Disconnect.
  - **Tables & RAM → Remove** goes back to the stock variables.

The app is offered for other files of unknown type too, because WhatsApp and Drive do not pass on the file extension. It refuses anything that is not a `.vfrvars` file.

## Before you share

Recordings and run logs contain the names and addresses of the custom variables you read.
