//! A private provider for the pictures of a share. A text or a URL needs no provider.

use exact_module_schema::android::Component;
use exact_plan::{bytecode::instructions_of, Opcode, Plan, StrId};

pub(super) const ID: &str = "@exact/share";
pub(super) const PROVIDER: &str = include_str!("SharedPngs.kt");

pub(super) fn used(plan: &Plan) -> bool {
    // The lowerer writes None for an omitted fourth argument. With a fifth (HTML),
    // skip a single value, and keep the provider if we can't prove the omission.
    plan.actions.iter().any(|action| {
        let mut prev = [Opcode::Unit; 2];
        for ins in instructions_of(plan.code_at(action.body)).flatten() {
            if ins.op == Opcode::Command && plan.str(StrId(ins.args[0] as u32)) == "share" {
                let files = match (ins.args[1], prev) {
                    (4, [_, Opcode::None]) => false,
                    (5, [Opcode::None, Opcode::Str | Opcode::LoadSlot | Opcode::LoadDerive | Opcode::LoadParam]) => false,
                    _ => true,
                };
                if files {
                    return true;
                }
            }
            prev = [prev[1], ins.op];
        }
        false
    })
}

pub(super) fn provider() -> Component {
    let attributes = [
        ("authorities", "${applicationId}.exact-share"),
        ("exported", "false"),
        ("grantUriPermissions", "true"),
    ];
    Component {
        element: "provider".into(),
        name: "exact.modules.exact_share.SharedPngs".into(),
        attributes: attributes.map(|(k, v)| (k.into(), v.into())).into(),
        metadata: Default::default(),
        properties: Default::default(),
        filters: vec![],
    }
}
