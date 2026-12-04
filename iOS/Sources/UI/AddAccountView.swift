import SwiftUI

struct AddAccountView: View {
    private enum Method: String, Identifiable {
        case webLogin, cookie

        var id: String { rawValue }
    }

    @EnvironmentObject private var container: AppContainer
    @Environment(\.dismiss) private var dismiss
    @FocusState private var isEditingName: Bool
    @State private var accountName = ""
    @State private var method: Method?
    @State private var didAddAccount = false

    var body: some View {
        Form {
            Section("账号信息") {
                TextField("账号名称（可选）", text: $accountName)
                    .submitLabel(.done)
                    .focused($isEditingName)
            }

            Section {
                Button {
                    choose(.webLogin)
                } label: {
                    Label("Google 网页登录", systemImage: "safari")
                }

                Button {
                    choose(.cookie)
                } label: {
                    Label("导入 Cookie", systemImage: "square.and.arrow.down")
                }
            } header: {
                Text("添加方式")
            }
        }
        .navigationTitle("添加账号")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .toolbar {
            if isEditingName {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { isEditingName = false }
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .onSubmit { isEditingName = false }
        .sheet(item: $method, onDismiss: {
            if didAddAccount { dismiss() }
        }) { method in
            let target = AccountSetupTarget.new(label: accountName.trimmingCharacters(in: .whitespacesAndNewlines))
            Group {
                switch method {
                case .webLogin:
                    LoginWebViewSheet(target: target, onAccountAdded: markAccountAdded)
                case .cookie:
                    CookieImportSheet(target: target, onAccountAdded: markAccountAdded)
                }
            }
            .appPresentationTheme()
        }
    }

    private func choose(_ method: Method) {
        isEditingName = false
        self.method = method
    }

    private func markAccountAdded() {
        didAddAccount = true
    }
}
