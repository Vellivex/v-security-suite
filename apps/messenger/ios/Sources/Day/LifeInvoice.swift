// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Public fields of a single saved quote or invoice. The PDF renderer only
/// receives this projection, never the archive, account ID or private notes.
struct LifeInvoice: Equatable {
    enum Style { case title, heading, label, line, amount, total, terms }
    struct Paragraph: Equatable {
        let text: String
        let style: Style
        init(_ text: String,_ style: Style) { self.text = text; self.style = style }
    }
    let heading: String
    let paragraphs: [Paragraph]
    let filename: String

    init(_ item: LifeEntry) throws {
        guard item.kind.document, item.valid else { throw DayProblem.invalid }
        let date = DateFormatter()
        date.locale = Locale(identifier:"en_GB")
        date.timeZone = item.calendar.timeZone
        date.dateFormat = "dd MMM yyyy"
        let type = item.kind.rawValue
        heading = type.uppercased() + "     " + item.reference
        filename = type + ".pdf"
        let due = item.kind == .invoice ? "Due " : "Valid until "
        let timing = "Issued " + date.string(from:item.issued) + "      " + due + date.string(from:item.date)
        var rows = [Paragraph(item.title,.title),Paragraph(timing,.amount),
                    Paragraph("FROM",.heading),Paragraph(item.seller,.label),
                    Paragraph("FOR",.heading),Paragraph(item.customer,.label)]
        for line in item.lines {
            rows.append(Paragraph(line.title,.line))
            let costs = "\(line.count) × " + LifeGBP.display(line.price) + "     ·     " + LifeGBP.display(line.total)
            rows.append(Paragraph(costs,.amount))
        }
        rows.append(Paragraph("Total (GBP)     " + LifeGBP.display(item.total),.total))
        if !item.message.isEmpty { rows.append(Paragraph(item.message,.terms)) }
        paragraphs = rows
    }
}
