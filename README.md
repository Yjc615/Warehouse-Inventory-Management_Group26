# Warehouse Inventory

Group 26's COMP 3500SEF project manages stock and outbound orders for one warehouse. It uses Java, an embedded H2 database and a browser interface.

## Run locally

Open a terminal in this directory. Install a JDK version 17 or later and make sure both `java` and `javac` are on PATH. The required libraries are included in `lib/`.

**Windows PowerShell**

```powershell
New-Item -ItemType Directory -Force build/classes | Out-Null
javac --release 17 -encoding UTF-8 -cp "lib/*" -d build/classes (Get-ChildItem src/wms/*.java).FullName
java -cp "build/classes;lib/*" wms.Main
```

**macOS or Linux**

```sh
mkdir -p build/classes
javac --release 17 -encoding UTF-8 -cp 'lib/*' -d build/classes src/wms/*.java
java -cp 'build/classes:lib/*' wms.Main
```

Open [Warehouse Inventory](http://127.0.0.1:8080). Stop the server with Ctrl+C. Restarting it keeps records in `data/warehouse.mv.db` and requires a new sign-in. To use a separate rehearsal database and port, append `jdbc:h2:./data/rehearsal-01 8081` to the Java launch command and open port 8081.

## Demonstration accounts

| Username | Permissions | Password |
|---|---|---|
| viewer | View and search inventory, orders and the stock ledger | ViewerG26! |
| clerk | Also receive or correct stock, reserve orders, dispatch and cancel | ClerkG26@ |
| manager | Also create and retire products | ManagerG26# |

## Try the workflow

1. Sign in as `manager`, create SKU `BOLT-01` with name `Steel bolts` and low-stock threshold `5`, then receive 100 units.
2. Enter `BOLT-01,30` under **Reserve an outbound order**. Inventory should show 100 on hand, 30 reserved and 70 available. An order for another 80 should identify the short SKU and leave the whole order unrecorded.
3. Click **Dispatch**. The result should be 70 on hand, 0 reserved and 70 available. Choosing **Cancel** on a reserved order releases its reservation and leaves the on-hand quantity unchanged.
4. To correct an excess receipt, enter the SKU and quantity under **Delete stock** and confirm. A clerk should consult a manager first. Reserved units are protected and the ledger records the correction. A manager can retire a product when its stock is zero. Its SKU stays reserved and its history remains searchable.
5. Search inventory by SKU or product name. For orders, enter one order ID, SKU, status or username. The stock ledger has one general search field for SKU, movement, user, number or date. Clear the text to show all records.

If a write loses its reply, use **Retry original request** under **Unconfirmed requests**. The same tab and signed-in account can recover the original request after reload. Retrying applies it once, even if the server saved it the first time. If the tab was closed or tab storage was unavailable, check the ledger before entering a new write.

## Bundled libraries

| Library | Purpose | Upstream and license |
|---|---|---|
| H2 2.3.232 | Local database and transactions | [H2 project](https://github.com/h2database/h2database/releases/tag/version-2.3.232) · [MPL 2.0 or EPL 1.0](https://h2database.com/html/license.html) |
| Gson 2.11.0 | JSON requests and responses | [Gson project](https://github.com/google/gson/releases/tag/gson-parent-2.11.0) · [Apache 2.0](https://github.com/google/gson/blob/gson-parent-2.11.0/LICENSE) |
