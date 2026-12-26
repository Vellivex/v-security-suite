// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct DayScreen: View {
    @ObservedObject var model: VxMessenger
    var inbox: () -> Void = {}

    var body: some View {
        if let active = model.voiceAccount, !model.maximumRequested {
            LifeDashboard(model:model,inbox:inbox).id(active).privacySensitive()
        }
    }
}

@MainActor private struct LifeDashboard: View {
    @ObservedObject var model: VxMessenger
    let inbox: () -> Void
    @StateObject private var library = DayLibrary()
    @State private var configuring = false
    @Environment(\.dynamicTypeSize) private var size

    private var visible: [LifeModule] { LifeModule.allCases.filter(library.book.shows) }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment:.leading,spacing:18) {
                    if let notice = library.notice { Text(notice).foregroundStyle(.orange) }
                    if library.ready {
                        HStack {
                            Text(Date.now.formatted(.dateTime.weekday(.wide).day().month(.wide))).font(.headline)
                            Spacer()
                            Button("Customise") { configuring = true }.buttonStyle(.bordered)
                        }
                        if visible.isEmpty { Text("Choose Customise to add sections.") }
                        LazyVGrid(columns:[GridItem(.adaptive(minimum:size.isAccessibilitySize ? 280 : 148),spacing:12)],spacing:12) {
                            ForEach(visible) { section in
                                if section == .messages {
                                    Button(action:inbox) { tile(section) }
                                } else {
                                    NavigationLink { page(section) } label: { tile(section) }
                                }
                            }
                        }.buttonStyle(.plain)
                        NavigationLink {
                            DayOrganizer(model:model,library:library,section:nil)
                        } label: {
                            Label("Open all plans in My day",systemImage:"list.bullet.rectangle")
                                .frame(maxWidth:.infinity,minHeight:42)
                        }.buttonStyle(.bordered)
                        Text("Your private entries stay on this iPhone. Signing out or removing Messenger can erase them. Hiding a section keeps its records.")
                            .font(.footnote).foregroundStyle(.secondary)
                    } else { Button("Reload Life") { library.load(model) } }
                }.padding()
            }
            .navigationTitle("Vellivex Life")
            .onAppear { library.load(model) }
            .sheet(isPresented:$configuring) {
                NavigationStack {
                    Form {
                        Section {
                            ForEach(LifeModule.allCases) { section in
                                Toggle(isOn:Binding(get:{ library.book.shows(section) },set:{ enabled in
                                    library.change(model) { $0.display(section,visible:enabled) }
                                })) { Label(section.rawValue,systemImage:section.icon) }
                            }
                        } footer: { Text("Choose shortcuts for this account on this iPhone. You can bring them back here.") }
                        if let notice = library.notice { Text(notice).foregroundStyle(.orange) }
                    }
                    .navigationTitle("Your dashboard")
                    .toolbar { Button("Done") { configuring = false } }
                }
            }
        }
    }

    @ViewBuilder private func page(_ module: LifeModule) -> some View {
        switch module {
        case .money, .business: LifeOfficeView(model:model,library:library,business:module == .business)
        case .alerts: LifeAlertsView(model:model)
        default: DayOrganizer(model:model,library:library,section:module)
        }
    }

    private func tile(_ section: LifeModule) -> some View {
        let accent = [LifeModule.family,.games,.business].contains(section) ? Color(red:0.74,green:0.76,blue:1) : Brand.ice
        return VStack(alignment:.leading,spacing:6) {
            Image(systemName:section.icon).font(.title2).foregroundStyle(accent).padding(.bottom,8)
            Text(section.rawValue).font(.headline)
            Text(section.detail(library.book)).font(.footnote).foregroundStyle(.secondary)
        }
        .padding(15).frame(maxWidth:.infinity,minHeight:120,alignment:.leading)
        .background(LinearGradient(colors:[accent.opacity(0.17),Brand.panel],startPoint:.topLeading,endPoint:.bottomTrailing),
                    in:RoundedRectangle(cornerRadius:18))
        .overlay(RoundedRectangle(cornerRadius:18).stroke(accent.opacity(0.14)))
        .accessibilityElement(children:.combine)
    }
}
