// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

private struct LifeEdit: Identifiable {
    let original: LifeEntry?
    let draft: LifeEntry
    var id: UUID { draft.id }
}

@MainActor struct LifeOfficeView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var library: DayLibrary
    let business: Bool
    @State private var month = Date()
    @State private var editing: LifeEdit?
    @State private var removing: LifeEntry?
    @State private var paying: LifeEntry?
    @State private var exporting: LifeEntry?
    @State private var filter: LifeKind?
    @State private var scope = "All"
    @State private var query = ""

    private var book: LifeOffice { library.book.office }
    private var kinds: [LifeKind] { LifeKind.allCases.filter { $0.business == business } }
    private var records: [LifeEntry] {
        let now = Date()
        return book.rows.filter { item in
            guard item.kind.business == business, filter == nil || item.kind == filter,
                  scope != "Due" || item.due(now), scope != "Month" || !item.kind.dated || item.inMonth(month)
            else { return false }
            let terms = [item.title,item.reference,item.kind.rawValue,item.customer,item.note,item.message] +
                item.shares.map(\.name) + item.lines.map(\.title)
            return query.isEmpty || terms.contains { $0.localizedCaseInsensitiveContains(query) }
        }.sorted { a,b in
            let due = a.due(now), otherDue = b.due(now)
            if due != otherDue { return due }
            return due && a.date < b.date
        }
    }

    var body: some View {
        List {
            if let message = library.notice { Text(message).foregroundStyle(.orange) }
            if library.ready {
                summary
                Section {
                    Picker("Category",selection:$filter) {
                        Text("All").tag(nil as LifeKind?)
                        ForEach(kinds) { kind in Text(kind.rawValue).tag(Optional(kind)) }
                    }
                    Picker("Show",selection:$scope) {
                        ForEach(["All","Month","Due"],id:\.self) { Text($0) }
                    }.pickerStyle(.segmented)
                    if records.isEmpty { Text("No matching entries").foregroundStyle(.secondary) }
                    ForEach(records) { item in row(item) }
                    addMenu
                } footer: {
                    Text("Swipe to delete. Entries stay in Life on this iPhone. You record payments yourself. No money is moved.")
                }
            } else { Button("Reload") { library.load(model) } }
        }
        .navigationTitle(business ? "Business" : "Money")
        .searchable(text:$query,prompt:"Search private entries")
        .autocorrectionDisabled()
        .toolbar { addMenu.disabled(!library.ready) }
        .sheet(item:$exporting) { item in LifeExportSheet(model:model,item:item) }
        .sheet(item:$editing) { item in
            LifeOfficeEditor(model:model,library:library,editing:item)
        }
        .alert("Delete this entry?",isPresented:Binding(get:{ removing != nil },set:{ if !$0 { removing = nil } }),
               presenting:removing) { entry in
            Button("Delete",role:.destructive) { library.change(model) { try $0.office.replace(entry,with:nil) } }
            Button("Cancel",role:.cancel) {}
        } message: { entry in
            Text(entry.kind == .budget ? "Linked bills and expenses will stay in your records without a budget." : "This cannot be undone.")
        }
        .alert("Record this bill as paid?",isPresented:Binding(get:{ paying != nil },set:{ if !$0 { paying = nil } }),
               presenting:paying) { entry in
            Button("Record payment") { library.change(model) { try $0.office.paid(entry,at:Date()) } }
            Button("Cancel",role:.cancel) {}
        } message: { entry in
            Text(entry.cycle == .once ? "This adds an expense for today and marks the bill paid." :
                    "This adds an expense for today and advances the bill by one payment period.")
        }
        .onAppear { library.load(model) }
    }

    private var addMenu: some View {
        Menu {
            ForEach(kinds) { kind in
                Button(kind.rawValue) {
                    editing = LifeEdit(original:nil,draft:book.newRecord(kind))
                }
            }
        } label: { Label("New entry",systemImage:"plus.circle.fill") }
    }

    private var summary: some View {
        Section {
            HStack {
                Button("Previous month",systemImage:"chevron.left") { shift(-1) }.labelStyle(.iconOnly)
                Spacer()
                Text(month.formatted(.dateTime.month(.wide).year())).font(.headline)
                Spacer()
                Button("Next month",systemImage:"chevron.right") { shift(1) }.labelStyle(.iconOnly)
            }.buttonStyle(.borderless)
            if business {
                amount("Invoices due this month",book.total(.invoice,in:month))
                amount("Costs",book.total(.cost,in:month))
                let minutes = book.rows.filter { $0.kind == .hours && $0.inMonth(month) }.reduce(0) { $0 + $1.minutes }
                amount("Time · \(minutes / 60) h \(minutes % 60) min",book.total(.hours,in:month))
                amount("Unpaid invoices · all dates",book.total(.invoice,outstanding:true))
            } else {
                let budgets = book.total(.budget)
                let spent = book.total(.expense,in:month)
                amount("Monthly budgets",budgets)
                amount("Expenses",spent)
                if budgets > 0 { amount("Balance after expenses",budgets - spent) }
                amount("Pending bills this month",book.total(.bill,in:month,outstanding:true))
                amount("Unsettled splits · all dates",book.total(.split,outstanding:true))
            }
        } footer: {
            Text(business ? "Invoice totals use the due date. Work time and costs use the date recorded." :
                    "Expenses include unbudgeted spending. Each repeating bill shows its next payment only.")
        }
    }

    private func shift(_ delta: Int) {
        let calendar = Calendar.current
        if let start = calendar.dateInterval(of:.month,for:month)?.start,
           let next = calendar.date(byAdding:.month,value:delta,to:start) { month = next }
    }

    private func amount(_ label: String,_ value: Int64) -> some View {
        LabeledContent(label) {
            ProtectedMessageText(text:LifeGBP.display(value)).monospacedDigit()
                .foregroundStyle(value < 0 ? Color.orange : Brand.ice)
        }
    }

    private func row(_ item: LifeEntry) -> some View {
        VStack(alignment:.leading,spacing:8) {
            Button {
                editing = LifeEdit(original:item,draft:item)
            } label: {
                VStack(alignment:.leading,spacing:4) {
                    HStack {
                        Text(item.kind.rawValue + (item.reference.isEmpty ? "" : " · " + item.reference))
                        Spacer()
                        if item.done { Image(systemName:"checkmark.circle.fill").accessibilityLabel("Completed") }
                        if item.due(Date()) { Text("Due").foregroundStyle(.orange) }
                    }.font(.caption).foregroundStyle(.secondary)
                    ProtectedMessageText(text:item.title).font(.headline)
                    if item.kind.dated {
                        Text(item.date.formatted(date:.abbreviated,time:.shortened)).font(.caption)
                    }
                    if item.kind.amount || item.kind.document {
                        ProtectedMessageText(text:detail(item)).monospacedDigit().font(.subheadline)
                    }
                }.frame(maxWidth:.infinity,alignment:.leading).contentShape(Rectangle())
            }.buttonStyle(.plain)
            if item.kind.document {
                Button("Review PDF",systemImage:"doc.text") { exporting = item }.buttonStyle(.bordered)
            }
            if item.kind == .bill && !item.done {
                Button("Record as paid") { paying = item }.buttonStyle(.bordered)
            } else if item.kind == .quote {
                Button("Create invoice") {
                    do { editing = try LifeEdit(original:nil,draft:book.invoice(from:item)) }
                    catch { library.notice = DayProblem.stale.localizedDescription }
                }.buttonStyle(.bordered)
            }
        }.padding(.vertical,4)
            .swipeActions { Button("Delete",role:.destructive) { removing = item } }
    }

    private func detail(_ item: LifeEntry) -> String {
        let value = LifeGBP.display(item.total)
        switch item.kind {
        case .budget: return "\(value) · \(LifeGBP.display(item.total - book.spent(item.id,in:month))) left"
        case .saving: return "\(LifeGBP.display(item.progress)) of \(value)"
        case .debt: return (item.receivable ? "Owed to me · " : "I owe · ") + LifeGBP.display(item.remaining)
        case .split: return "\(value) · \(LifeGBP.display(item.remaining)) outstanding"
        case .hours: return "\(item.minutes) min · \(value)"
        case .bill: return value + " · " + item.cycle.rawValue
        default: return value
        }
    }
}

private struct LifeLineDraft: Identifiable {
    let id = UUID()
    var title = ""
    var quantity = "1"
    var price = ""
    var line: LifeLine {
        LifeLine(title:title.trimmingCharacters(in:.whitespacesAndNewlines),count:Int(quantity) ?? 0,
                 price:LifeGBP.parse(price) ?? -1)
    }
}

@MainActor private struct LifeOfficeEditor: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var library: DayLibrary
    let original: LifeEntry?
    @State private var draft: LifeEntry
    @State private var price: String
    @State private var progress: String
    @State private var minutes: String
    @State private var names: String
    @State private var lines: [LifeLineDraft]
    @State private var failed = false
    @Environment(\.dismiss) private var dismiss

    init(model: VxMessenger, library: DayLibrary, editing: LifeEdit) {
        self.model = model
        self.library = library
        self.original = editing.original
        let source = editing.draft
        _draft = State(initialValue:source)
        _price = State(initialValue:source.pence == 0 ? "" : LifeGBP.input(source.pence))
        _progress = State(initialValue:source.progress == 0 ? "" : LifeGBP.input(source.progress))
        _minutes = State(initialValue:source.minutes == 0 ? "" : String(source.minutes))
        _names = State(initialValue:source.shares.map(\.name).joined(separator:"\n"))
        _lines = State(initialValue:source.lines.isEmpty ? [LifeLineDraft()] : source.lines.map {
            LifeLineDraft(title:$0.title,quantity:String($0.count),price:LifeGBP.input($0.price))
        })
    }

    private var kind: LifeKind { draft.kind }
    private var book: LifeOffice { library.book.office }
    private var cleaned: LifeEntry {
        var entry = draft
        entry.title = trim(draft.title)
        entry.note = trim(draft.note)
        entry.seller = trim(draft.seller)
        entry.customer = trim(draft.customer)
        entry.message = trim(draft.message)
        if kind.amount {
            entry.pence = price.isEmpty && kind == .hours ? 0 : LifeGBP.parse(price) ?? -1
        }
        if kind.tracked { entry.progress = progress.isEmpty ? 0 : LifeGBP.parse(progress) ?? -1 }
        if kind == .hours { entry.minutes = Int(minutes) ?? 0 }
        if kind == .bill, entry.cycle != .once {
            if entry.cycle != original?.cycle || entry.date != original?.date { entry.anchor = entry.date }
        } else { entry.anchor = nil }
        if kind == .split {
            let people = names.split(separator:"\n").map { trim(String($0)) }.filter { !$0.isEmpty }
            if people != entry.shares.map(\.name) || entry.pence != draft.pence {
                entry.shares = people.map { LifeShare(name:$0) }
            }
        }
        if kind.document { entry.lines = lines.map(\.line) }
        return entry
    }

    private func trim(_ text: String) -> String { text.trimmingCharacters(in:.whitespacesAndNewlines) }
    private var duplicate: Bool {
        guard kind == .customer || kind == .budget else { return false }
        let title = trim(draft.title).lowercased()
        return book.rows.contains { $0.kind == kind && $0.id != draft.id && $0.title.lowercased() == title }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if kind.document { Text(draft.reference).font(.headline) }
                    TextField(kind == .customer ? "Customer name" : "Title",text:$draft.title)
                    if kind.customerField { customer }
                    if kind.document { TextField("Your business and address",text:$draft.seller,axis:.vertical) }
                    if kind == .reply || kind.document {
                        TextField(kind == .reply ? "Reply text" : "Terms (optional)",text:$draft.message,axis:.vertical)
                            .lineLimit(2...8)
                    }
                } footer: {
                    if duplicate { Text("That name is in use. Choose a different one.") }
                    else if kind.document { Text("Enter a title, customer and business details. Only saved documents use a number.") }
                }
                if kind.dated { dates }
                if kind.amount { amounts }
                if kind == .split { split }
                if kind.document { document }
                Section {
                    TextField("Private notes",text:$draft.note,axis:.vertical).lineLimit(2...8)
                } footer: {
                    Text("Titles can use 96 characters. Names and addresses can use 256, terms and replies 700, private notes 800.")
                }
                if failed { Text(library.notice ?? "Couldn’t save this entry.").foregroundStyle(.orange) }
            }
            .navigationTitle(kind.rawValue).navigationBarTitleDisplayMode(.inline)
            .autocorrectionDisabled().privacySensitive()
            .toolbar {
                ToolbarItem(placement:.cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement:.confirmationAction) {
                    Button("Save") {
                        let entry = cleaned
                        if library.change(model,{ try $0.office.replace(original,with:entry) }) { dismiss() }
                        else { failed = true }
                    }.disabled(!cleaned.valid || duplicate)
                }
            }
        }
    }

    @ViewBuilder private var customer: some View {
        let customers = book.rows.filter { $0.kind == .customer }
        TextField(kind.document ? "Customer and address" : "Customer (optional)",text:$draft.customer,axis:.vertical)
        if !customers.isEmpty {
            Menu("Choose customer") {
                ForEach(customers) { item in Button(item.title) { draft.customer = item.title } }
            }
        }
    }

    private var dates: some View {
        Section {
            if kind.document { DatePicker("Issued",selection:$draft.issued,displayedComponents:.date) }
            DatePicker(kind == .quote ? "Valid until" : kind.canFinish ? "Due" : "Date",selection:$draft.date)
            if kind == .bill {
                Picker("Repeat",selection:$draft.cycle) {
                    ForEach(DayCycle.allCases,id:\.self) { Text($0.rawValue).tag($0) }
                }
            } else if kind.canFinish {
                Toggle(kind == .invoice ? "Paid" : "Completed",isOn:$draft.done)
            }
        } footer: {
            if kind.document && draft.date < draft.issued { Text("Choose a date on or after issue.") }
            else if kind.canFinish { Text("Open items appear on Today. Choose an optional one-time local reminder there.") }
        }.environment(\.timeZone,TimeZone(identifier:draft.zone) ?? .current)
    }

    private var amounts: some View {
        Section {
            if kind == .debt { Toggle("Owed to me",isOn:$draft.receivable) }
            if kind == .hours { TextField("Minutes worked",text:$minutes).keyboardType(.numberPad) }
            TextField(kind == .hours ? "Hourly rate in £ (optional)" : "Amount in £",text:$price).keyboardType(.decimalPad)
            if kind.tracked {
                TextField(kind == .saving ? "Saved so far in £" : "Repaid so far in £",text:$progress).keyboardType(.decimalPad)
            }
            if kind.canBudget {
                Picker("Budget",selection:$draft.budget) {
                    Text("Unassigned").tag(nil as UUID?)
                    ForEach(book.rows.filter { $0.kind == .budget }) { item in
                        Text(verbatim:item.title).tag(Optional(item.id))
                    }
                }
            }
            if cleaned.valid, kind == .hours || kind.tracked {
                LabeledContent(kind == .hours ? "Total" : "Remaining",value:LifeGBP.display(cleaned.remaining))
            }
        } footer: {
            if kind == .hours { Text("Enter 1 to 1,440 minutes. Totals round to the nearest penny.") }
            else if kind == .budget { Text("This spending limit applies each month. Assign expenses and bills to track it.") }
            else if kind.tracked { Text("Enter a positive total. Progress cannot exceed the total.") }
            else { Text("Use a positive amount in pounds and pence, such as 12.50.") }
        }
    }

    private var split: some View {
        let item = cleaned
        return Section {
            TextField("Names, one per line",text:$names,axis:.vertical).lineLimit(3...24)
            if let parts = LifeGBP.split(item.pence,count:item.shares.count), item.valid {
                ForEach(item.shares.indices,id:\.self) { i in
                    let person = item.shares[i]
                    let label = person.name + " · " + LifeGBP.display(parts[i])
                    if i == 0 { Text(verbatim:label + " · payer") }
                    else if draft.shares.map(\.name) == item.shares.map(\.name), draft.pence == item.pence {
                        Toggle(label,isOn:Binding(get:{ person.settled },set:{ paid in
                            if draft.shares.indices.contains(i) { draft.shares[i].settled = paid }
                        }))
                    } else { Text(verbatim:label) }
                }
            }
        } header: { Text("Equal shares") } footer: {
            Text("Put the payer first. Use 2 to 24 different names of up to 40 characters. Spare pennies go to the first names. Save first, then reopen to mark repayments. Changing names or total resets repayments.")
        }
    }

    private var document: some View {
        Section {
            ForEach($lines) { $line in
                VStack(alignment:.leading,spacing:8) {
                    TextField("Item or service",text:$line.title)
                    HStack {
                        TextField("Quantity",text:$line.quantity).keyboardType(.numberPad)
                        Text("×")
                        TextField("Unit price in £",text:$line.price).keyboardType(.decimalPad)
                    }
                    if line.line.valid { Text(LifeGBP.display(line.line.total)).font(.caption).foregroundStyle(.secondary) }
                    let prices = book.rows.filter { $0.kind == .price }
                    if !prices.isEmpty {
                        Menu("Use saved price") {
                            ForEach(prices) { price in
                                Button(price.title) {
                                    line.title = price.title
                                    line.price = LifeGBP.input(price.pence)
                                }
                            }
                        }
                    }
                }
            }.onDelete { lines.remove(atOffsets:$0) }
            Button("Add item",systemImage:"plus") { lines.append(LifeLineDraft()) }.disabled(lines.count >= 12)
            LabeledContent("Total",value:LifeGBP.display(cleaned.total)).font(.headline)
        } header: { Text("Items") } footer: {
            Text("Use up to 12 items, with a quantity from 1 to 999 each and a positive document total. Swipe to remove.")
        }
    }
}
